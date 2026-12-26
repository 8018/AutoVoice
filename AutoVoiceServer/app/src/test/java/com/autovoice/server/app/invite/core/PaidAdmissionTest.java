package com.autovoice.server.app.invite.core;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.dialogue.Reply;

import com.autovoice.server.app.GatewayModelTransport;

import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.cost.DeviceIdentity;
import com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class PaidAdmissionTest {
    @TempDir Path dir;
    private SqliteInviteStore open(long member, long site) {
        return new SqliteInviteStore(dir.resolve("db"), Clock.fixed(Instant.EPOCH.plusSeconds(1234567890), ZoneOffset.UTC),
                100, member, 150, site);
    }

    private static MockResponse tool(int n) {
        return new MockResponse().setBody("""
                {"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"call%d","type":"function",
                "function":{"name":"poi_search","arguments":"{\\"query\\":\\"point%d\\"}"}}]}}]}
                """.formatted(n,n));
    }

    private static MockResponse answer() {
        return new MockResponse().setBody("""
                {"choices":[{"message":{"role":"assistant","content":"ok"}}]}
                """);
    }

    private static CompletableFuture<Reply> chat(DeepSeekLlmProvider provider, SqliteInviteStore db, DeviceIdentity id) {
        return provider.chat("query", new SessionContext("s", "zh", Map.of()), "u", new StageGate() {
            public boolean tryStart() { return true; }
            public boolean tryPaidStart() { return db.charge(id, 0, 1); }
        });
    }

    private static DeepSeekLlmProvider model(MockWebServer server) {
        return new DeepSeekLlmProvider(new GatewayModelTransport(new OkHttpClient()), "test", server.url("/").toString(),
                NoopTelemetryRecorder.INSTANCE, () -> List.of(new FunctionTool("poi_search", "lookup",
                "{\"type\":\"object\"}", ToolExecutionTraits.INDEPENDENT_QUERY)), 5000, (name, args) -> "local", null);
    }

    private static void usage(SqliteInviteStore db, DeviceIdentity id, long member, long site) {
        var rows = db.members();
        assertEquals(member, rows.stream().filter(r -> r.memberId().equals(id.memberId())).findFirst().orElseThrow().modelUnits());
        assertEquals(site, rows.stream().mapToLong(r -> r.modelUnits()).sum());
    }

    @Test void localSafetySingleAndThreeRoundAttempts() throws Exception {
        var db = open(4, 5);
        var id = db.activate(db.create("").code(), "i", "k", "");
        try (var server = new MockWebServer(); var provider = model(server)) {
            server.enqueue(answer());
            server.enqueue(tool(1));
            server.enqueue(tool(2));
            server.enqueue(answer());
            provider.chat("\u79cd\u65cf\u6b67\u89c6", new SessionContext("s","zh",Map.of()), "blocked", new StageGate() {
                public boolean tryStart() { return true; }
                public boolean tryPaidStart() { throw new AssertionError(); }
            }).get(5,TimeUnit.SECONDS);
            assertEquals(0, server.getRequestCount());
            usage(db, id, 0, 0);
            chat(provider, db, id).get(5,TimeUnit.SECONDS);
            assertEquals(1, server.getRequestCount());
            usage(db, id, 1, 1);
            chat(provider, db, id).get(5,TimeUnit.SECONDS);
            assertEquals(4, server.getRequestCount());
            usage(db, id, 4, 4);
        }
    }

    @Test void lastUnitBlocksFollowupAndPersistsThroughRebindAndReopen() throws Exception {
        var db = open(1, 2);
        var id = db.activate(db.create("").code(), "i", "k", "");
        try (var server = new MockWebServer(); var provider = model(server)) {
            server.enqueue(tool(1));
            server.enqueue(answer());
            denied(chat(provider, db, id));
            var next = db.activate(db.replace(id.memberId()).code(), "next", "new", "");
            denied(chat(provider, open(1, 2), next));
            assertEquals(1, server.getRequestCount());
            usage(db, next, 1, 1);
        }
    }

    private static void denied(CompletableFuture<Reply> result) {
        try {
            result.get(5,TimeUnit.SECONDS);
            fail("expected failure");
        } catch (ExecutionException | CancellationException expected) {
            // Transport counts and both balances are checked after each scenario.
        } catch (Exception unexpected) { fail(unexpected); }
    }

    @Test void staleVersionFailedWriteAndExhaustedSiteNeverSend() throws Exception {
        var db = open(1, 1);
        var old = db.activate(db.create("").code(), "i", "k", "");
        var other = db.activate(db.create("").code(), "other", "key", "");
        var id = db.activate(db.replace(old.memberId()).code(), "next", "new", "");
        try (var server = new MockWebServer(); var provider = model(server);
             var conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("db"));
             var sql = conn.createStatement()) {
            server.enqueue(answer());
            server.enqueue(answer());
            denied(chat(provider, db, old));
            sql.execute("CREATE TRIGGER reject_charge AFTER INSERT ON invite_usage BEGIN SELECT RAISE(ABORT,'failure'); END");
            denied(chat(provider, db, id));
            sql.execute("DROP TRIGGER reject_charge");
            usage(db, id, 0, 0);
            assertEquals(0, server.getRequestCount());
            chat(provider, db, id).get(5,TimeUnit.SECONDS);
            denied(chat(provider, db, other));
            assertEquals(1, server.getRequestCount());
            usage(db, other, 0, 1);
        }
    }

    @Test void concurrentRequestsCompeteForTheLastUnit() throws Exception {
        var db = open(1, 1);
        var id = db.activate(db.create("").code(), "i", "k", "");
        try (var server = new MockWebServer(); var provider = model(server); var pool = Executors.newFixedThreadPool(2)) {
            server.enqueue(answer());
            server.enqueue(answer());
            var barrier = new CyclicBarrier(2);
            Callable<Integer> run = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                try { chat(provider, db, id).get(5,TimeUnit.SECONDS); return 1; }
                catch (ExecutionException | CancellationException denied) { return 0; }
            };
            var first = pool.submit(run);
            var second = pool.submit(run);
            assertEquals(1, first.get() + second.get());
            assertEquals(1, server.getRequestCount());
            usage(db, id, 1, 1);
        }
    }

    @Test void failedAttemptIsRetainedAndAutomatic503ReplayBlocked() throws Exception {
        var db = open(2, 2);
        var id = db.activate(db.create("").code(), "i", "k", "");
        try (var server = new MockWebServer(); var provider = model(server)) {
            server.enqueue(new MockResponse().setResponseCode(503).setHeader("Retry-After","0"));
            server.enqueue(answer());
            denied(chat(provider, db, id));
            assertEquals(1, server.getRequestCount());
            usage(db, id, 1, 1);
            chat(provider, db, id).get(5,TimeUnit.SECONDS);
            assertEquals(2, server.getRequestCount());
            usage(db, id, 2, 2);
        }
    }
}
