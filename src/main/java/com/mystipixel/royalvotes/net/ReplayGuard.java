package com.mystipixel.royalvotes.net;

import com.vexsoftware.votifier.model.Vote;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Remembers recent votes so the same one arriving twice counts once. v1 has no challenge, so anyone who
 * captured a v1 packet could otherwise send it again for another reward; v2 is already bound to the
 * connection's challenge, but a site resending a vote it thinks was lost is caught here too.
 *
 * <p>Bounded: entries leave after the window, and past {@code maxEntries} the oldest go first.
 */
public final class ReplayGuard {

    public static final int DEFAULT_MAX_ENTRIES = 10_000;

    private final long windowMillis;
    private final int maxEntries;
    private final LongSupplier clock;
    // insertion order is arrival order, so expired entries are always at the head
    private final LinkedHashMap<String, Long> seen = new LinkedHashMap<>();

    public ReplayGuard(long windowMillis, int maxEntries) {
        this(windowMillis, maxEntries, () -> System.nanoTime() / 1_000_000L);
    }

    ReplayGuard(long windowMillis, int maxEntries, LongSupplier clockMillis) {
        this.windowMillis = windowMillis;
        this.maxEntries = Math.max(1, maxEntries);
        this.clock = clockMillis;
    }

    public long windowMillis() {
        return windowMillis;
    }

    /** The identity of a vote: same site, same player, same timestamp is the same vote. */
    public static String key(Vote vote) {
        return String.valueOf(vote.getServiceName()) + '\n'
                + String.valueOf(vote.getUsername()).trim().toLowerCase(Locale.ROOT) + '\n'
                + vote.getTimeStamp();
    }

    /**
     * True unless this vote was already seen within the window. A vote with no timestamp (blank or "0",
     * which some sites send) has nothing to tell two real votes apart, so it is never treated as a repeat.
     */
    public boolean firstSeen(Vote vote) {
        String timestamp = vote.getTimeStamp() == null ? "" : vote.getTimeStamp().trim();
        if (timestamp.isEmpty() || timestamp.equals("0")) {
            return true;
        }
        return firstSeen(key(vote));
    }

    /** True the first time a key is seen within the window; false for a repeat. */
    public synchronized boolean firstSeen(String key) {
        long now = clock.getAsLong();
        Iterator<Map.Entry<String, Long>> oldest = seen.entrySet().iterator();
        while (oldest.hasNext()) {
            if (now - oldest.next().getValue() < windowMillis) {
                break;
            }
            oldest.remove();
        }
        if (seen.containsKey(key)) {
            return false;
        }
        seen.put(key, now);
        if (seen.size() > maxEntries) {
            Iterator<String> eldest = seen.keySet().iterator();
            eldest.next();
            eldest.remove();
        }
        return true;
    }

    synchronized int size() {
        return seen.size();
    }
}
