package com.autovoice.server.skillmcp;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RegistryLifecycleTest {
    @Test void startupAndWebhooksShareOneWorkerAndStopTogether() throws Exception {
        var workers = new LinkedBlockingQueue<Thread>();
        var loop = new SkillPlatformSyncLoop(60_000, () -> workers.add(Thread.currentThread()));
        try (loop) {
            loop.start();
            loop.start();
            var first = workers.poll(5, TimeUnit.SECONDS);
            assertNotNull(first);
            loop.request();
            assertSame(first, workers.poll(5, TimeUnit.SECONDS));
        }
        loop.start();
        loop.request();
        assertTrue(workers.isEmpty());
    }

    @Test void rejectedCandidateClosesOnlyNewSessionsAndRetirementWaitsForTheLastLease() {
        var pool = new McpSessionPool((config, timeout) -> McpToolSession.replay(config, Map.of(), (n, a) -> ""), 100);
        var sessions = new LinkedHashMap<String, McpToolSession>();
        var old = pool.connect(source("old"), sessions);
        var previous = new RegistrySnapshot(1, sessions, Map.of(), Map.of(), "", "", 0);
        var candidate = new LinkedHashMap<>(sessions);
        var fresh = pool.connect(source("new"), candidate);
        assertThrows(IllegalArgumentException.class, () -> pool.connect(source("old"), candidate));
        pool.discard(previous, candidate);
        assertTrue(fresh.isClosed());
        assertFalse(old.isClosed());
        try (var first = previous.acquire()) {
            try (var second = previous.acquire()) {
                pool.retire(previous, Map.of());
                assertFalse(old.isClosed());
            }
            assertFalse(old.isClosed());
        }
        assertTrue(old.isClosed());
    }

    private static SkillConfig source(String id) {
        return new SkillConfig(id, id, "", "http://localhost", "", "", "[]", true, 0);
    }
}
