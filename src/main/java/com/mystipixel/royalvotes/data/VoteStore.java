package com.mystipixel.royalvotes.data;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * Player totals, the offline queue and the party counter, in one {@code data.yml}. Changes are main-thread
 * only; {@link #peek}, {@link #pendingCount} and {@link #top} may also be read by async placeholders.
 * Saves copy the data into a plain snapshot on the main thread, then build the YAML and write it through
 * a temp file on one writer thread, so a crash mid-write cannot truncate the data file and writes land
 * in order.
 */
public final class VoteStore {

    private final JavaPlugin plugin;
    private final File file;
    private final Map<UUID, PlayerStats> stats = new ConcurrentHashMap<>();
    // lowercase username to queued votes; keyed by name because that is all a vote carries
    private final Map<String, List<PendingVote>> pending = new ConcurrentHashMap<>();
    private int partyCount;
    private boolean dirty;
    // rebuilt on the main thread only; async readers get the last published list
    private volatile List<PlayerStats> topCache = List.of();
    private volatile boolean topStale = true;
    private final AtomicBoolean topRebuildQueued = new AtomicBoolean();
    private final Object writeLock = new Object();
    private long saveSequence;
    private long writtenSequence;
    private final ExecutorService writer = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "RoyalVotes data writer");
        thread.setDaemon(true);
        return thread;
    });

    private record StatsRow(UUID uuid, String name, int total, int streak, int bestStreak,
                            long lastVoteDay, long lastVote) {
    }

    private record Snapshot(int partyCount, List<StatsRow> stats, Map<String, List<PendingVote>> pending) {
    }

    public VoteStore(JavaPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "data.yml");
    }

    public void load() {
        stats.clear();
        pending.clear();
        topStale = true;
        if (!file.isFile()) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        partyCount = yaml.getInt("party.count", 0);

        ConfigurationSection players = yaml.getConfigurationSection("players");
        if (players != null) {
            for (String key : players.getKeys(false)) {
                ConfigurationSection entry = players.getConfigurationSection(key);
                UUID uuid;
                try {
                    uuid = UUID.fromString(key);
                } catch (IllegalArgumentException notUuid) {
                    continue;
                }
                if (entry == null) {
                    continue;
                }
                PlayerStats loaded = new PlayerStats(uuid, entry.getString("name", "?"));
                loaded.total(entry.getInt("total"));
                loaded.streak(entry.getInt("streak"));
                loaded.bestStreak(entry.getInt("best-streak"));
                loaded.lastVoteDay(entry.getLong("last-vote-day", PlayerStats.NEVER));
                loaded.lastVote(entry.getLong("last-vote"));
                stats.put(uuid, loaded);
            }
        }

        ConfigurationSection queued = yaml.getConfigurationSection("pending");
        if (queued != null) {
            for (String name : queued.getKeys(false)) {
                List<PendingVote> votes = new ArrayList<>();
                for (Map<?, ?> raw : queued.getMapList(name)) {
                    Object service = raw.get("service");
                    Object received = raw.get("received");
                    if (service == null || !(received instanceof Number time)) {
                        continue;
                    }
                    Object username = raw.get("username");
                    Object address = raw.get("address");
                    votes.add(new PendingVote(service.toString(),
                            username == null ? name : username.toString(),
                            address == null ? "" : address.toString(), time.longValue()));
                }
                if (!votes.isEmpty()) {
                    pending.put(votes.get(0).username().toLowerCase(Locale.ROOT), votes);
                }
            }
        }
    }

    public PlayerStats stats(UUID uuid, String name) {
        PlayerStats found = stats.computeIfAbsent(uuid, id -> new PlayerStats(id, name));
        if (!name.equals(found.name())) {
            found.name(name);
            markDirty();
        }
        return found;
    }

    /** Stats if this player has ever voted; never creates an entry. */
    public PlayerStats peek(UUID uuid) {
        return stats.get(uuid);
    }

    public PlayerStats findByName(String name) {
        for (PlayerStats entry : stats.values()) {
            if (entry.name().equalsIgnoreCase(name)) {
                return entry;
            }
        }
        return null;
    }

    /**
     * Most votes first. Cached until the next change, since placeholders ask for it every tick or so.
     * Off the main thread this is the last list built there, and a rebuild is queued if it is stale.
     */
    public List<PlayerStats> top() {
        if (topStale) {
            if (plugin.getServer().isPrimaryThread()) {
                topStale = false;
                List<PlayerStats> sorted = new ArrayList<>(stats.values());
                sorted.removeIf(entry -> entry.total() <= 0);
                // Lambdas, not method references: total() and name() are overloaded with their setters.
                sorted.sort(Comparator.comparingInt((PlayerStats entry) -> entry.total()).reversed()
                        .thenComparing(entry -> entry.name(), String.CASE_INSENSITIVE_ORDER));
                topCache = List.copyOf(sorted);
            } else if (plugin.isEnabled() && topRebuildQueued.compareAndSet(false, true)) {
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    topRebuildQueued.set(false);
                    top();
                });
            }
        }
        return topCache;
    }

    /**
     * Queue a vote for an offline player.
     *
     * @return false when their queue is full and the vote was dropped
     */
    public boolean enqueue(PendingVote vote, int maxPerPlayer) {
        List<PendingVote> votes = pending.computeIfAbsent(vote.username().toLowerCase(Locale.ROOT),
                name -> new ArrayList<>());
        if (votes.size() >= maxPerPlayer) {
            return false;
        }
        votes.add(vote);
        markDirty();
        return true;
    }

    /** Remove and return everything queued for a name, oldest first. */
    public List<PendingVote> drain(String username) {
        List<PendingVote> votes = pending.remove(username.toLowerCase(Locale.ROOT));
        if (votes == null) {
            return List.of();
        }
        markDirty();
        votes.sort(Comparator.comparingLong(PendingVote::receivedAt));
        return votes;
    }

    /** Put drained votes back, for a batch that could not be paid. Ignores the per-player cap. */
    public void requeue(List<PendingVote> votes) {
        for (PendingVote vote : votes) {
            pending.computeIfAbsent(vote.username().toLowerCase(Locale.ROOT), name -> new ArrayList<>()).add(vote);
        }
        if (!votes.isEmpty()) {
            markDirty();
        }
    }

    public int pendingCount(String username) {
        List<PendingVote> votes = pending.get(username.toLowerCase(Locale.ROOT));
        return votes == null ? 0 : votes.size();
    }

    /** Drop queued votes older than the cutoff; mistyped usernames would otherwise sit here forever. */
    public int expire(long cutoffMillis) {
        int removed = 0;
        var iterator = pending.values().iterator();
        while (iterator.hasNext()) {
            List<PendingVote> votes = iterator.next();
            int before = votes.size();
            votes.removeIf(vote -> vote.receivedAt() < cutoffMillis);
            removed += before - votes.size();
            if (votes.isEmpty()) {
                iterator.remove();
            }
        }
        if (removed > 0) {
            markDirty();
        }
        return removed;
    }

    public int partyCount() {
        return partyCount;
    }

    public void partyCount(int partyCount) {
        this.partyCount = Math.max(0, partyCount);
        markDirty();
    }

    public void markDirty() {
        dirty = true;
        topStale = true;
    }

    public void saveIfDirty(boolean async) {
        if (!dirty) {
            return;
        }
        dirty = false;
        Snapshot snapshot = snapshot();
        long sequence = ++saveSequence;
        if (async) {
            try {
                writer.execute(() -> write(serialise(snapshot), sequence));
                return;
            } catch (RejectedExecutionException closed) {
                // writer already shut down; fall through and write here
            }
        }
        write(serialise(snapshot), sequence);
    }

    /**
     * Save now, and run {@code afterWrite} on the writer thread once the write is done, with true when
     * the file on disk holds this state. Used before paying queued votes, so a crash after the payout
     * cannot bring the queue back and pay it twice. When the writer is already shut down this writes
     * here and runs {@code afterWrite} straight away.
     */
    public void saveThen(Consumer<Boolean> afterWrite) {
        dirty = false;
        Snapshot snapshot = snapshot();
        long sequence = ++saveSequence;
        try {
            writer.execute(() -> afterWrite.accept(write(serialise(snapshot), sequence)));
            return;
        } catch (RejectedExecutionException closed) {
            // fall through
        }
        afterWrite.accept(write(serialise(snapshot), sequence));
    }

    /** Finish queued writes, then write whatever is still dirty on this thread. Call on disable. */
    public void close() {
        writer.shutdown();
        try {
            if (!writer.awaitTermination(30, TimeUnit.SECONDS)) {
                plugin.getLogger().warning("data.yml writer did not finish in 30s; saving anyway.");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        saveIfDirty(false);
    }

    // field copies only, so the main thread never pays for the YAML
    private Snapshot snapshot() {
        List<StatsRow> rows = new ArrayList<>(stats.size());
        for (PlayerStats entry : stats.values()) {
            rows.add(new StatsRow(entry.uuid(), entry.name(), entry.total(), entry.streak(),
                    entry.bestStreak(), entry.lastVoteDay(), entry.lastVote()));
        }
        Map<String, List<PendingVote>> queued = new LinkedHashMap<>();
        for (Map.Entry<String, List<PendingVote>> entry : pending.entrySet()) {
            queued.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        return new Snapshot(partyCount, rows, queued);
    }

    private static String serialise(Snapshot snapshot) {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("party.count", snapshot.partyCount());
        for (StatsRow entry : snapshot.stats()) {
            String base = "players." + entry.uuid();
            yaml.set(base + ".name", entry.name());
            yaml.set(base + ".total", entry.total());
            yaml.set(base + ".streak", entry.streak());
            yaml.set(base + ".best-streak", entry.bestStreak());
            yaml.set(base + ".last-vote-day", entry.lastVoteDay());
            yaml.set(base + ".last-vote", entry.lastVote());
        }
        // Bedrock-style names can start with '.', which is YamlConfiguration's path separator, so the
        // key is made path-safe. Loading never reads the key back: each vote carries its username.
        ConfigurationSection queued = yaml.createSection("pending");
        for (Map.Entry<String, List<PendingVote>> entry : snapshot.pending().entrySet()) {
            List<Map<String, Object>> votes = new ArrayList<>();
            for (PendingVote vote : entry.getValue()) {
                Map<String, Object> raw = new LinkedHashMap<>();
                raw.put("service", vote.service());
                raw.put("username", vote.username());
                raw.put("address", vote.address());
                raw.put("received", vote.receivedAt());
                votes.add(raw);
            }
            queued.set(entry.getKey().replace('.', '_'), votes);
        }
        return yaml.saveToString();
    }

    // true when the file now holds this snapshot or a newer one
    private boolean write(String serialised, long sequence) {
        synchronized (writeLock) {
            // the shutdown write can race a queued one; never let an older snapshot replace a newer one
            if (sequence <= writtenSequence) {
                return true;
            }
            writtenSequence = sequence;
            try {
                File folder = file.getParentFile();
                if (!folder.isDirectory() && !folder.mkdirs()) {
                    throw new IOException("could not create " + folder);
                }
                File temp = new File(folder, "data.yml.tmp");
                Files.writeString(temp.toPath(), serialised, StandardCharsets.UTF_8);
                try {
                    Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                return true;
            } catch (IOException failed) {
                plugin.getLogger().log(Level.SEVERE, "Could not save data.yml. Vote totals since the"
                        + " last successful save will be lost on restart", failed);
                return false;
            }
        }
    }
}
