package com.mystipixel.royalvotes.net;

import com.google.gson.JsonObject;
import com.vexsoftware.votifier.model.Vote;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

// Real sockets on loopback, short deadlines: each test finishes in well under two seconds.
class VoteServerTest {

    private static final String TOKEN = "test-token";

    private final BlockingQueue<Vote> received = new LinkedBlockingQueue<>();
    private final List<Socket> clients = new ArrayList<>();
    private VoteServer server;

    @AfterEach
    void tearDown() {
        for (Socket client : clients) {
            try {
                client.close();
            } catch (IOException ignored) {
            }
        }
        if (server != null) {
            server.stop();
        }
    }

    private void start(VoteServer.Limits limits, KeyPair keys, ReplayGuard replays) throws IOException {
        server = new VoteServer(Logger.getAnonymousLogger(), "127.0.0.1", 0,
                keys == null ? null : keys.getPrivate(), service -> TOKEN, received::add, false, limits, replays);
        server.start();
    }

    private Socket connect() throws IOException {
        return connectFrom(null);
    }

    private Socket connectFrom(InetAddress local) throws IOException {
        Socket client = new Socket();
        clients.add(client);
        if (local != null) {
            client.bind(new InetSocketAddress(local, 0));
        }
        client.connect(new InetSocketAddress("127.0.0.1", server.localPort()), 1000);
        client.setSoTimeout(3000);
        return client;
    }

    /** The greeting line, or null when the server closed the connection without one. */
    private static String greeting(Socket client) throws IOException {
        InputStream in = client.getInputStream();
        StringBuilder line = new StringBuilder();
        int b;
        while ((b = in.read()) != -1 && b != '\n') {
            line.append((char) b);
        }
        return b == -1 && line.isEmpty() ? null : line.toString();
    }

    private static boolean closedByServer(Socket client) throws IOException {
        try {
            return client.getInputStream().read() == -1;
        } catch (SocketTimeoutException stillOpen) {
            return false;
        } catch (IOException reset) {
            return true;
        }
    }

    private static byte[] v2(String challenge, String service, String username, long timestamp) {
        JsonObject payload = new JsonObject();
        payload.addProperty("serviceName", service);
        payload.addProperty("username", username);
        payload.addProperty("address", "1.2.3.4");
        payload.addProperty("timestamp", timestamp);
        payload.addProperty("challenge", challenge);
        String payloadText = payload.toString();
        JsonObject envelope = new JsonObject();
        envelope.addProperty("payload", payloadText);
        envelope.addProperty("signature",
                Base64.getEncoder().encodeToString(VoteProtocol.hmac(TOKEN, payloadText)));
        byte[] body = envelope.toString().getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x73);
        out.write(0x3A);
        out.write(body.length >> 8);
        out.write(body.length & 0xFF);
        out.writeBytes(body);
        return out.toByteArray();
    }

    /** Sends a v2 vote the way a vote site does: greeting, whole packet at once, read the reply. */
    private String sendV2(Socket client, String username, long timestamp) throws IOException {
        String greeting = greeting(client);
        assertNotNull(greeting, "server closed the connection without greeting");
        String challenge = greeting.split(" ")[2];
        client.getOutputStream().write(v2(challenge, "ExampleSite.com", username, timestamp));
        client.getOutputStream().flush();
        return new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
    }

    @Test
    void slowDripClientIsDroppedAtTheOverallDeadline() throws Exception {
        start(new VoteServer.Limits(4, 0, 500), null, null);
        Socket client = connect();
        assertNotNull(greeting(client));
        long started = System.nanoTime();
        boolean closed = false;
        // a byte every 150 ms would keep a per-read timeout of 500 ms happy forever
        for (int i = 0; i < 20 && !closed; i++) {
            try {
                client.getOutputStream().write(0x73);
                client.getOutputStream().flush();
            } catch (IOException reset) {
                closed = true;
                break;
            }
            client.setSoTimeout(150);
            closed = closedByServer(client);
        }
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(closed, "slow client was never dropped");
        assertTrue(elapsed < 1500, "dropped only after " + elapsed + " ms");
    }

    @Test
    void connectionsPastThePerAddressCapAreClosedImmediately() throws Exception {
        start(new VoteServer.Limits(8, 2, 3000), null, null);
        Socket first = connect();
        Socket second = connect();
        assertNotNull(greeting(first));
        assertNotNull(greeting(second));

        long started = System.nanoTime();
        assertNull(greeting(connect()), "third connection from one address was served");
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1000);

        // closing one frees its slot for a real vote
        first.close();
        String reply = null;
        for (int attempt = 0; attempt < 20 && reply == null; attempt++) {
            Socket retry = connect();
            String greeting = greeting(retry);
            if (greeting == null) {
                Thread.sleep(50);
                continue;
            }
            String challenge = greeting.split(" ")[2];
            retry.getOutputStream().write(v2(challenge, "ExampleSite.com", "Steve", 1L));
            reply = new String(retry.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        }
        assertEquals("{\"status\":\"ok\"}", reply);
        assertEquals("Steve", received.poll(1, TimeUnit.SECONDS).getUsername());
    }

    @Test
    void saturatedPoolClosesNewConnectionsInsteadOfQueueingThem() throws Exception {
        start(new VoteServer.Limits(2, 0, 3000), null, null);
        assertNotNull(greeting(connect()));
        assertNotNull(greeting(connect()));
        long started = System.nanoTime();
        assertNull(greeting(connect()), "connection past the pool size was served");
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1000,
                "saturated connection was held instead of closed");
    }

    @Test
    void twentyIdleConnectionsFromOneAddressDoNotBlockAVoteFromAnother() throws Exception {
        InetAddress other = InetAddress.getByName("127.0.0.2");
        try (Socket probe = new Socket()) {
            probe.bind(new InetSocketAddress(other, 0));
        } catch (IOException notRoutable) {
            assumeTrue(false, "127.0.0.2 is not usable on this machine");
        }
        start(new VoteServer.Limits(4, 2, 3000), null, null);
        for (int i = 0; i < 20; i++) {
            connect();                           // idle: never sends anything
        }
        Thread.sleep(100);
        long started = System.nanoTime();
        assertEquals("{\"status\":\"ok\"}", sendV2(connectFrom(other), "Alex", 2L));
        assertEquals("Alex", received.poll(1, TimeUnit.SECONDS).getUsername());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1000);
    }

    @Test
    void idleConnectionsFreeTheirWorkersAtTheDeadline() throws Exception {
        start(new VoteServer.Limits(4, 0, 400), null, null);
        for (int i = 0; i < 20; i++) {
            connect();
        }
        Thread.sleep(600);                       // past the deadline every idle connection is gone
        assertEquals("{\"status\":\"ok\"}", sendV2(connect(), "Alex", 3L));
        assertNotNull(received.poll(1, TimeUnit.SECONDS));
    }

    @Test
    void replayedV1VoteIsIgnored() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keys = generator.generateKeyPair();
        start(new VoteServer.Limits(4, 0, 2000), keys, new ReplayGuard(600_000, 100));

        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, keys.getPublic());
        byte[] packet = cipher.doFinal("VOTE\nExampleSite.com\nSteve\n1.2.3.4\n1700000000\n"
                .getBytes(StandardCharsets.UTF_8));

        for (int i = 0; i < 3; i++) {
            try (Socket client = connect()) {
                assertNotNull(greeting(client));
                client.getOutputStream().write(packet);
                client.getOutputStream().flush();
                client.shutdownOutput();
                client.getInputStream().readAllBytes();   // the server closes once it has handled it
            }
        }
        assertNotNull(received.poll(1, TimeUnit.SECONDS));
        assertNull(received.poll(200, TimeUnit.MILLISECONDS), "a replayed v1 vote was counted twice");
    }

    @Test
    void sameV2VoteResentOnANewChallengeCountsOnce() throws Exception {
        start(new VoteServer.Limits(4, 0, 2000), null, new ReplayGuard(600_000, 100));
        assertEquals("{\"status\":\"ok\"}", sendV2(connect(), "Steve", 1700000000000L));
        assertEquals("{\"status\":\"ok\"}", sendV2(connect(), "Steve", 1700000000000L));
        assertEquals("{\"status\":\"ok\"}", sendV2(connect(), "Steve", 1700000000001L));
        assertNotNull(received.poll(1, TimeUnit.SECONDS));
        assertNotNull(received.poll(1, TimeUnit.SECONDS));
        assertNull(received.poll(200, TimeUnit.MILLISECONDS));
    }
}
