package com.mystipixel.royalvotes.net;

import com.vexsoftware.votifier.model.Vote;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Listens for vote sites. Plain blocking sockets on a bounded pool. The port is usually public, so a
 * connection gets one overall deadline (not a per-read timeout a slow-drip client can keep resetting),
 * each address may hold only a few connections at once, and a connection that finds every worker busy is
 * closed straight away instead of waiting in a queue. Real vote sites send the whole packet at once, so
 * none of this touches them.
 */
public final class VoteServer {

    /**
     * @param workers          connections handled at once; past that, new ones are closed immediately
     * @param maxPerAddress    connections one remote address may hold at once, 0 for no limit
     * @param deadlineMillis   time from accept to a fully read vote before the connection is dropped
     */
    public record Limits(int workers, int maxPerAddress, int deadlineMillis) {
        public static final Limits DEFAULT = new Limits(16, 6, 5000);

        public Limits {
            workers = Math.max(1, workers);
            maxPerAddress = Math.max(0, maxPerAddress);
            deadlineMillis = Math.max(100, deadlineMillis);
        }
    }

    private final Logger logger;
    private final String host;
    private final int port;
    private final PrivateKey rsaKey;
    private final Function<String, String> tokenLookup;
    private final Consumer<Vote> onVote;
    private final boolean debug;
    private final Limits limits;
    private final ReplayGuard replays;
    private final SecureRandom random = new SecureRandom();
    // only the acceptor adds; workers remove when they finish
    private final Map<InetAddress, Integer> perAddress = new ConcurrentHashMap<>();
    // connections a worker is handling, so stop() can close them instead of leaving workers blocked in read
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private long lastAcceptWarning;

    private ServerSocket socket;
    private ThreadPoolExecutor workers;
    private volatile boolean running;

    /**
     * @param rsaKey  null refuses v1 votes
     * @param replays remembers recent votes so a replayed one is ignored; null to keep no memory
     * @param onVote  called on a worker thread; the receiver hops to the main thread itself
     */
    public VoteServer(Logger logger, String host, int port, PrivateKey rsaKey,
                      Function<String, String> tokenLookup, Consumer<Vote> onVote, boolean debug,
                      Limits limits, ReplayGuard replays) {
        this.logger = logger;
        this.host = host;
        this.port = port;
        this.rsaKey = rsaKey;
        this.tokenLookup = tokenLookup;
        this.onVote = onVote;
        this.debug = debug;
        this.limits = limits == null ? Limits.DEFAULT : limits;
        this.replays = replays;
    }

    public void start() throws IOException {
        socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(InetAddress.getByName(host), port));
        running = true;

        // No queue: a connection either gets a worker now or is closed. A queued connection would spend
        // its deadline waiting, and a queue is exactly what idle connections used to fill.
        workers = new ThreadPoolExecutor(limits.workers(), limits.workers(), 30, TimeUnit.SECONDS,
                new SynchronousQueue<>(), task -> {
                    Thread thread = new Thread(task, "RoyalVotes-connection");
                    thread.setDaemon(true);
                    return thread;
                });
        workers.allowCoreThreadTimeOut(true);

        Thread acceptor = new Thread(this::acceptLoop, "RoyalVotes-acceptor");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    public void stop() {
        running = false;
        if (socket != null) {
            try {
                socket.close();                  // unblocks accept()
            } catch (IOException ignored) {
            }
        }
        if (workers != null) {
            workers.shutdownNow();
        }
        for (Socket client : open) {
            closeQuietly(client);                // a worker blocked in read() ignores the interrupt
        }
        open.clear();
    }

    public boolean isRunning() {
        return running && socket != null && !socket.isClosed();
    }

    /** The bound port, useful when started on port 0. */
    public int localPort() {
        return socket == null ? -1 : socket.getLocalPort();
    }

    private void acceptLoop() {
        while (running) {
            Socket client;
            try {
                client = socket.accept();
            } catch (IOException failed) {
                if (!running || socket.isClosed()) {
                    return;
                }
                // e.g. too many open files: transient, so keep listening rather than stop taking votes
                long now = System.nanoTime();
                if (lastAcceptWarning == 0 || now - lastAcceptWarning >= TimeUnit.SECONDS.toNanos(30)) {
                    lastAcceptWarning = now;
                    logger.log(Level.WARNING, "Vote listener could not accept a connection, retrying", failed);
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                continue;
            }
            dispatch(client);
        }
    }

    private void dispatch(Socket client) {
        InetAddress address = client.getInetAddress();
        boolean claimed = false;
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limits.deadlineMillis());
            if (!claim(address)) {
                if (debug) {
                    logger.warning("Closed a connection from " + address.getHostAddress() + ": it already has "
                            + limits.maxPerAddress() + " open");
                }
                closeQuietly(client);
                return;
            }
            claimed = true;
            open.add(client);
            workers.execute(() -> {
                try {
                    handle(client, deadline);
                } finally {
                    open.remove(client);
                    release(address);
                }
            });
        } catch (RejectedExecutionException saturated) {
            open.remove(client);
            release(address);
            closeQuietly(client);
            if (debug && running) {
                logger.warning("Closed a connection from " + address.getHostAddress() + ": all "
                        + limits.workers() + " workers are busy");
            }
        } catch (Throwable unexpected) {
            open.remove(client);
            if (claimed) {
                release(address);
            }
            closeQuietly(client);
            if (running) {
                logger.log(Level.WARNING, "Unexpected error taking a vote connection", unexpected);
            }
        }
    }

    private boolean claim(InetAddress address) {
        if (limits.maxPerAddress() == 0) {
            return true;
        }
        boolean[] claimed = {false};
        perAddress.compute(address, (key, open) -> {
            int count = open == null ? 0 : open;
            if (count >= limits.maxPerAddress()) {
                return count;
            }
            claimed[0] = true;
            return count + 1;
        });
        return claimed[0];
    }

    private void release(InetAddress address) {
        if (limits.maxPerAddress() == 0) {
            return;
        }
        perAddress.computeIfPresent(address, (key, open) -> open <= 1 ? null : open - 1);
    }

    private void handle(Socket client, long deadline) {
        String remote = String.valueOf(client.getRemoteSocketAddress());
        try (client) {
            InputStream in = new DeadlineInputStream(client, deadline);
            OutputStream out = client.getOutputStream();

            String challenge = new BigInteger(130, random).toString(32);
            out.write(VoteProtocol.greeting(challenge).getBytes(StandardCharsets.UTF_8));
            out.flush();

            Vote vote = VoteProtocol.read(in, out, challenge, rsaKey, tokenLookup);
            if (replays != null && !replays.firstSeen(vote)) {
                if (debug) {
                    logger.warning("Ignored a duplicate vote from " + remote + " (" + vote.getServiceName()
                            + ", " + vote.getUsername() + ", " + vote.getTimeStamp() + "): replayed or resent");
                }
                return;
            }
            onVote.accept(vote);
        } catch (VoteProtocol.VoteException rejected) {
            // port scanners hit this constantly, so only log it while debugging a vote site
            if (debug) {
                logger.warning("Rejected vote from " + remote + ": " + rejected.getMessage());
            }
        } catch (IOException dropped) {
            if (debug) {
                logger.warning("Connection from " + remote + " dropped: " + dropped.getMessage());
            }
        } catch (RuntimeException unexpected) {
            logger.log(Level.WARNING, "Unexpected error handling a vote from " + remote, unexpected);
        }
    }

    private static void closeQuietly(Socket client) {
        try {
            client.close();
        } catch (IOException ignored) {
        }
    }

    /**
     * Socket input with one deadline for the whole connection: each read gets only the time that is left,
     * so a client sending a byte every few seconds runs out of time instead of resetting a timeout.
     */
    static final class DeadlineInputStream extends InputStream {
        private final Socket socket;
        private final InputStream in;
        private final long deadline;

        DeadlineInputStream(Socket socket, long deadlineNanos) throws IOException {
            this.socket = socket;
            this.in = socket.getInputStream();
            this.deadline = deadlineNanos;
        }

        private void arm() throws IOException {
            long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (left <= 0) {
                throw new SocketTimeoutException("connection deadline passed");
            }
            socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, left));
        }

        @Override
        public int read() throws IOException {
            arm();
            return in.read();
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            arm();
            return in.read(buffer, offset, length);
        }
    }
}
