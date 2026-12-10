package com.mystipixel.royalvotes.net;

import com.vexsoftware.votifier.model.Vote;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReplayGuardTest {

    private final AtomicLong now = new AtomicLong(1_000_000);

    @Test
    void repeatWithinTheWindowIsIgnored() {
        ReplayGuard guard = new ReplayGuard(10_000, 100, now::get);
        assertTrue(guard.firstSeen("a"));
        now.addAndGet(9_999);
        assertFalse(guard.firstSeen("a"));
        assertTrue(guard.firstSeen("b"));
    }

    @Test
    void repeatAfterTheWindowCountsAgain() {
        ReplayGuard guard = new ReplayGuard(10_000, 100, now::get);
        assertTrue(guard.firstSeen("a"));
        now.addAndGet(10_000);
        assertTrue(guard.firstSeen("a"));
        assertFalse(guard.firstSeen("a"));
    }

    @Test
    void memoryIsBounded() {
        ReplayGuard guard = new ReplayGuard(10_000, 3, now::get);
        for (int i = 0; i < 10; i++) {
            assertTrue(guard.firstSeen("vote-" + i));
        }
        assertEquals(3, guard.size());
        assertFalse(guard.firstSeen("vote-9"));
        assertTrue(guard.firstSeen("vote-0"), "the oldest entry should have been evicted");
    }

    @Test
    void expiredEntriesAreDropped() {
        ReplayGuard guard = new ReplayGuard(10_000, 100, now::get);
        for (int i = 0; i < 50; i++) {
            guard.firstSeen("vote-" + i);
        }
        now.addAndGet(20_000);
        guard.firstSeen("fresh");
        assertEquals(1, guard.size());
    }

    @Test
    void keyIgnoresUsernameCaseButNotTimestampOrService() {
        String key = ReplayGuard.key(new Vote("Site", "Steve", "1.2.3.4", "100"));
        assertEquals(key, ReplayGuard.key(new Vote("Site", "steve", "5.6.7.8", "100")));
        assertNotEquals(key, ReplayGuard.key(new Vote("Site", "Steve", "1.2.3.4", "101")));
        assertNotEquals(key, ReplayGuard.key(new Vote("Other", "Steve", "1.2.3.4", "100")));
    }
}
