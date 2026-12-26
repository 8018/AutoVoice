package com.autovoice.server.gateway;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.businesscatalog.speech.OperationSink;

import com.autovoice.server.app.GatewayModelTransport;

import com.autovoice.server.contracts.invite.ProviderPricing;
import com.autovoice.server.businesscatalog.NavigationRoutePreview;

import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.cost.DeviceIdentity;

import com.autovoice.server.app.invite.admin.InviteAdminController;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.autovoice.server.app.invite.core.SqliteInviteStore;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.invite.*;
import com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.autovoice.server.ttsgateway.RemoteTtsProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import okhttp3.mockwebserver.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.*;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;

import org.springframework.test.util.ReflectionTestUtils;

import javax.net.ssl.*;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Proxy;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real WSS and provider HTTP. The one-use ticket issuer and upstream services are synthetic. */
class InviteJointWssTest implements VoiceAccess {
    @EnableAutoConfiguration
    @EnableWebSocket
    static class Server {}

    @TempDir static Path certificates;
    static final String password = UUID.randomUUID().toString();
    static final ObjectMapper json = new ObjectMapper();
    static Path key;
    static OkHttpClient client;
    final Map<String, DeviceIdentity> tickets = new ConcurrentHashMap<>();
    final Map<String, GatewayConnection> states = new ConcurrentHashMap<>();
    final SessionRegistry registry = new SessionRegistry();
    final ConnectionQuota quota = new ConnectionQuota(1);
    final MockWebServer upstream = new MockWebServer();
    final CountDownLatch entered = new CountDownLatch(1);
    final CompletableFuture<Void> release = new CompletableFuture<>();
    final AtomicInteger frames = new AtomicInteger();
    final AtomicInteger requestsStarted = new AtomicInteger();
    final AtomicReference<Call> pending = new AtomicReference<>();
    final List<Peer> peers = new ArrayList<>();
    final OkHttpClient http = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
            .eventListener(new okhttp3.EventListener() {
                @Override public void requestHeadersStart(Call call) { requestsStarted.incrementAndGet(); }
                @Override public void callStart(Call call) { pending.set(call); }
            }).build();
    ServletWebServerApplicationContext context;
    @TempDir Path dir;
    Path database;
    SqliteInviteStore store;
    DeepSeekLlmProvider model;
    VoiceGatewayHandler gateway;
    DeviceIdentity first, other;
    Peer a, b;
    volatile boolean pause;

    @BeforeAll static void tls() throws Exception {
        key = certificates.resolve("gateway.p12");
        var tool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-keyalg", "EC", "-alias", "loopback", "-dname", "CN=localhost",
                "-ext", "SAN=ip:127.0.0.1", "-keystore", key.toString(), "-storetype", "PKCS12",
                "-storepass:env", "TEMP_PASS", "-validity", "1");
        tool.environment().put("TEMP_PASS", password);
        assertEquals(0, tool.start().waitFor());
        var manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        manager.init(KeyStore.getInstance(key.toFile(), password.toCharArray()));
        var ssl = SSLContext.getInstance("TLS");
        ssl.init(null, manager.getTrustManagers(), null);
        client = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY).sslSocketFactory(ssl.getSocketFactory(),
                (X509TrustManager) manager.getTrustManagers()[0]).build();
    }

    @Override public DeviceIdentity consume(String ticket, String device) {
        var id = tickets.remove(ticket);
        if (id == null || !id.deviceId().equals(device)) throw new InviteDenied("invalid_ticket");
        return id;
    }

    @Override public boolean active(DeviceIdentity id) { return store.active(id); }

    @Override public boolean charge(DeviceIdentity id, long millis, long units) {
        return store.charge(id, millis, units);
    }

    @Override public void settle(String attempt, com.autovoice.server.contracts.cost.CostLedger.Amount amount) {
        store.settle(attempt, amount);
    }

    @Override public boolean reserve(DeviceIdentity id, String attempt,
                                     com.autovoice.server.contracts.cost.CostLedger.Quote quote) {
        if (pause && first.equals(id)) {
            entered.countDown();
            release.orTimeout(6, SECONDS).join();
        }
        return store.reserve(id, attempt, quote);
    }

    @BeforeEach void open(TestInfo info) throws Exception {
        System.out.println("WSS " + info.getDisplayName());
        database = dir.resolve("db");
        store = new SqliteInviteStore(database, Clock.fixed(java.time.Instant.now(), java.time.ZoneOffset.UTC), 100, 4, 200, 5);
        first = store.activate(store.create("").code(), "a", "k1", "");
        other = store.activate(store.create("").code(), "b", "k2", "");
        upstream.start(InetAddress.getByName("127.0.0.1"), 0);
        model = new DeepSeekLlmProvider(new GatewayModelTransport(http), "test", url("/chat"), NoopTelemetryRecorder.INSTANCE,
                () -> List.of(new FunctionTool("poi_search", "lookup", "{\"type\":\"object\"}",
                        ToolExecutionTraits.INDEPENDENT_QUERY)), 5000, (name, args) -> "local", null);
        gateway = new VoiceGatewayHandler(new ClassicOnlineSpeechProvider((pcm, ctx) -> "test", model),
                com.autovoice.server.ttsgateway.TtsFixture.remote(http, url("/tts")), NluService.NONE, registry,
                GatewayOptions.builder().voiceAccess(this).authEnabled(true).connectionQuota(quota)
                        .routePreview(new Preview()).build());
        var handler = new WebSocketHandlerDecorator(gateway) {
            @Override public void handleMessage(WebSocketSession s, org.springframework.web.socket.WebSocketMessage<?> m)
                    throws Exception {
                super.handleMessage(s, m);
                var state = gateway.handshake().connection(s);
                if (state != null && state.ctx != null) states.put(state.ctx.sessionId(), state);
                frames.incrementAndGet();
            }
        };
        WebSocketConfigurer routes = r -> r.addHandler(handler, "/ws");
        context = (ServletWebServerApplicationContext) new SpringApplicationBuilder(Server.class)
                .initializers(c -> c.getBeanFactory().registerSingleton("testRoutes", routes))
                .run("--spring.config.name=joint-test", "--server.address=127.0.0.1", "--server.port=0",
                        "--server.ssl.enabled=true", "--server.ssl.key-store=" + key.toUri(),
                        "--server.ssl.key-store-password=" + password, "--server.ssl.key-store-type=PKCS12",
                        "--server.shutdown=immediate");
        a = new Peer(first, null);
        b = new Peer(other, null);
    }

    String url(String suffix) { return "http://127.0.0.1:" + upstream.getPort() + suffix; }

    @AfterEach void stop() throws Exception {
        release.complete(null);
        for (Peer peer : peers) peer.socket.close(1000, "");
        try {
            CompletableFuture.allOf(peers.stream().map(peer -> peer.terminated)
                    .toArray(CompletableFuture[]::new)).get(5, SECONDS);
        } finally {
            for (Peer peer : peers) if (!peer.terminated.isDone()) peer.socket.cancel();
            if (gateway != null) gateway.close();
            if (context != null) context.close();
            if (model != null) model.close();
            upstream.shutdown();
            http.connectionPool().evictAll();
            http.dispatcher().executorService().shutdown();
        }
    }

    @AfterAll static void closeClient() {
        if (client == null) return;
        client.dispatcher().executorService().shutdown();
        client.connectionPool().evictAll();
    }

    class Peer extends WebSocketListener {
        final Queue<String> received = new ConcurrentLinkedQueue<>();
        final BlockingQueue<JsonNode> inbox = new LinkedBlockingQueue<>();
        final CompletableFuture<Void> terminated = new CompletableFuture<>();
        final CompletableFuture<String> closed = new CompletableFuture<>();
        final WebSocket socket;
        final JsonNode ready;
        final String sid;

        Peer(DeviceIdentity id, JsonNode previous) throws Exception {
            var ticket = UUID.randomUUID().toString();
            tickets.put(ticket, id);
            var hello = new HashMap<String,Object>(Map.of("client", "test", "protocolVersion", "1.1",
                    "deviceId", id.deviceId(), "authToken", ticket,
                    "capabilities", List.of("text_recognition_v1", "navigation_route_preview")));
            if (previous != null) {
                hello.put("sessionId", previous.get("sessionId").asText());
                hello.put("resumeToken", previous.get("resumeToken").asText());
            }
            socket = client.newWebSocket(new Request.Builder().url("wss://127.0.0.1:"
                    + context.getWebServer().getPort() + "/ws").build(), this);
            peers.add(this);
            send("hello", hello);
            ready = receive("ready");
            sid = ready.get("sessionId").asText();
            until(() -> states.containsKey(sid));
        }

        void send(String type, Map<String,?> payload) throws Exception {
            assertTrue(socket.send(json.writeValueAsString(Map.of("type", type, "payload", payload))));
        }
        void text(String id) throws Exception {
            send("text_request", Map.of("sessionId", sid, "requestId", id, "utteranceId", id,
                    "segmentId", id, "text", "query", "language", "zh-CN", "inputSource", "text",
                    "contextVersion", 1, "context", Map.of()));
        }
        void tts(boolean stream) throws Exception {
            send("tts_request", Map.of("text", "test", "segmentId", "seg", "stream", stream));
        }
        JsonNode receive(String type) throws Exception {
            while (true) {
                var message = inbox.poll(5, SECONDS);
                assertNotNull(message, "missing " + type);
                assertNotEquals("error", message.path("type").asText(), message.at("/payload/code").asText());
                if (type.equals(message.path("type").asText())) return message.get("payload");
            }
        }
        @Override public void onMessage(WebSocket ws, String text) {
            received.add(text);
            try { inbox.add(json.readTree(text)); }
            catch (IOException e) { closed.completeExceptionally(e); }
        }
        @Override public void onFailure(WebSocket ws, Throwable t, Response r) {
            closed.completeExceptionally(t);
            terminated.complete(null);
        }
        @Override public void onClosed(WebSocket ws, int code, String reason) { terminated.complete(null); }
        @Override public void onClosing(WebSocket ws, int code, String reason) {
            ws.close(1000, "");
            closed.complete(reason);
        }
    }

    static void until(BooleanSupplier done) throws Exception {
        long end = System.nanoTime() + SECONDS.toNanos(5);
        while (!done.getAsBoolean() && System.nanoTime() < end) Thread.sleep(5);
        assertTrue(done.getAsBoolean());
    }

    void usage(int member, int control, int requests) {
        var rows = store.members();
        assertEquals(member, rows.stream().filter(r -> first.memberId().equals(r.memberId())).findFirst().orElseThrow().modelUnits());
        assertEquals(control, rows.stream().filter(r -> other.memberId().equals(r.memberId())).findFirst().orElseThrow().modelUnits());
        assertEquals(member + control, rows.stream().mapToLong(MemberView::modelUnits).sum());
        assertEquals(requests, upstream.getRequestCount());
        assertEquals(requests, requestsStarted.get());
        System.out.printf("member=%d control=%d site=%d http=%d%n", member, control, member + control, requests);
    }

    private static final String AUDIO = Base64.getEncoder().encodeToString(new byte[320]);

    void control() throws Exception {
        assertFalse(b.closed.isDone());
        upstream.enqueue(new MockResponse().setBody("{\"mime\":\"audio/pcm\",\"dataBase64\":\"" + AUDIO + "\"}"));
        b.tts(false);
        assertEquals(AUDIO, b.receive("tts_response").get("dataBase64").asText());
    }

    void released(long commit) throws Exception {
        var state = states.get(a.sid);
        assertEquals("DEVICE_REVOKED", a.closed.get(5, SECONDS));
        long closed = System.nanoTime();
        until(() -> state.closed && state.independent.isEmpty() && state.travelReady.isEmpty()
                && state.routePreviewPending.get() == null && http.dispatcher().runningCallsCount() == 0
                && gateway.drainStatus().get("producers").equals(0));
        long elapsed = System.nanoTime() - commit;
        System.out.printf("closeMs=%d releasedByMs=%d calls=0 producers=0 handles=0%n",
                NANOSECONDS.toMillis(closed - commit), NANOSECONDS.toMillis(elapsed));
        assertTrue(elapsed < SECONDS.toNanos(5));
        assertNull(registry.get(a.sid));
        assertNull(state.beginIndependent("late"));
        assertTrue(a.inbox.isEmpty());
        assertFalse(b.closed.isDone());
        assertEquals(1, quota.activeFor(other.memberId()));
    }

    long revoke() {
        assertTrue(store.revoke(first.deviceId()));
        return System.nanoTime();
    }

    static final String COSTS = "/internal/invite/v1/costs";
    static final String HEADER = "X-Invite-Service-Token";
    final String token = UUID.randomUUID().toString();

    CostLedger.Summary summary(MockMvc admin) throws Exception {
        var response = admin.perform(get(COSTS).header(HEADER, token))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readValue(response.getContentAsByteArray(), CostLedger.Summary.class);
    }

    void checkWire() {
        for (var peer : peers) {
            for (var frame : peer.received) {
                for (var field : List.of(token, first.memberId(), other.memberId(), "settledNanos", "heldNanos",
                        "cachedInputTokens", "prompt_cache_hit_tokens", "estimatedNanos", "invite_cost", "SQLITE_")) {
                    assertFalse(frame.contains(field), "internal data in WSS frame");
                }
            }
        }
    }

    @Test void reconcileProviderReceiptsAndBlockBothMembersAcrossReset() throws Exception {
        var admin = MockMvcBuilders.standaloneSetup(new InviteAdminController(store, token)).build();
        upstream.enqueue(new MockResponse().setBody("""
                {"choices":[{"message":{"role":"assistant","content":"ok"}}],
                 "usage":{"prompt_tokens":20,"completion_tokens":3,"prompt_cache_hit_tokens":10,
                          "prompt_cache_miss_tokens":10,"total_tokens":23}}
                """));
        a.text("metered");
        assertEquals("ok", a.receive("reply").path("text").asText());
        control();
        usage(1, 1, 2);

        var before = summary(admin);
        var modelCost = new CostLedger.Totals(44_400, 0, 1, 20, 3, 0, 0, 0, 1, 10);
        var speechCost = new CostLedger.Totals(400_000, 0, 1, 0, 0, 0, 0, 4, 1);
        assertEquals(new CostLedger.Totals(444_400, 0, 2, 20, 3, 0, 0, 4, 2, 10), before.today());
        assertEquals(before.today(), before.cumulative());
        assertEquals(List.of(new CostLedger.Row("DEEPSEEK", modelCost, modelCost),
                new CostLedger.Row("SAMBERT", speechCost, speechCost)), before.services());
        assertEquals(Set.of(new CostLedger.Row(first.memberId(), modelCost, modelCost),
                new CostLedger.Row(other.memberId(), speechCost, speechCost)), Set.copyOf(before.members()));

        var invoice = json.writeValueAsString(Map.of("date", before.date(), "service", "DEEPSEEK",
                "nanos", 20 * CostLedger.YUAN));
        var reset = json.writeValueAsString(Map.of("expectedCycle", before.cycle(), "confirmed", true));
        admin.perform(get(COSTS)).andExpect(status().isForbidden());
        admin.perform(post(COSTS + "/invoice").header(HEADER, "invalid").contentType("application/json")
                .content(invoice)).andExpect(status().isForbidden());
        admin.perform(post(COSTS + "/reset").contentType("application/json").content(reset))
                .andExpect(status().isForbidden());
        assertEquals(before, summary(admin));

        for (int i = 0; i < 2; i++) {
            admin.perform(post(COSTS + "/invoice").header(HEADER, token).contentType("application/json")
                    .content(invoice)).andExpect(status().isOk());
        }
        var blocked = summary(admin);
        assertTrue(blocked.blocked());
        assertEquals(100, blocked.level());
        assertEquals(4, blocked.alerts().size());
        assertEquals(20 * CostLedger.YUAN + 400_000, blocked.today().settledNanos());
        assertEquals(blocked.today(), blocked.cumulative());
        assertEquals(List.of(new CostLedger.Invoice(before.date(), CostLedger.Service.DEEPSEEK,
                20 * CostLedger.YUAN, 44_400L)), blocked.invoices());
        a.text("denied");
        assertEquals("QUOTA_EXCEEDED", a.closed.get(5, SECONDS));
        usage(1, 1, 2);

        for (int expected : List.of(200, 409)) {
            admin.perform(post(COSTS + "/reset").header(HEADER, token).contentType("application/json")
                    .content(reset)).andExpect(status().is(expected));
        }
        var after = summary(admin);
        assertEquals(before.cycle() + 1, after.cycle());
        assertEquals(blocked.today(), after.today());
        assertEquals(new CostLedger.Totals(0,0,0,0,0,0,0,0,0), after.cumulative());
        assertTrue(after.blocked());
        b.tts(false);
        assertEquals("QUOTA_EXCEEDED", b.closed.get(5, SECONDS));
        assertEquals(after, summary(admin));
        usage(1, 1, 2);
        checkWire();
    }

    @Test void failedLedgerWriteRollsBackUnitsAndStopsOutboundCalls() throws Exception {
        // Keep identity reads healthy and fail after the unit debit, inside the same transaction.
        try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath());
             var sql = db.createStatement()) {
            sql.execute("""
                    CREATE TRIGGER fail_cost BEFORE INSERT ON invite_cost
                    BEGIN SELECT RAISE(ABORT, 'invite_cost unavailable'); END
                    """);
        }
        var before = store.costs();
        a.text("failed");
        b.tts(false);
        for (var peer : peers) assertEquals("ACCESS_UNAVAILABLE", peer.closed.get(5, SECONDS));
        assertEquals(before, store.costs());
        usage(0, 0, 0);
        checkWire();
    }

    @Test void idle() throws Exception {
        released(revoke());
        control();
        usage(0, 1, 1);
    }

    @Test void revokedWhileStarting() throws Exception {
        pause = true;
        a.tts(false);
        assertTrue(entered.await(3, SECONDS));
        control();
        long committed = revoke();
        release.complete(null);
        released(committed);
        usage(0, 1, 1);
    }

    @Test void recoverThenReplace() throws Exception {
        upstream.enqueue(new MockResponse().setBody("{\"mime\":\"audio/pcm\",\"dataBase64\":\"" + AUDIO + "\"}"));
        a.tts(false);
        a.receive("tts_response");
        a.socket.close(1000, "");
        until(() -> quota.activeFor(first.memberId()) == 0);
        var original = a;
        a = new Peer(first, original.ready);
        assertEquals(original.sid, a.sid);
        assertEquals("resumed", a.ready.get("sessionState").asText());
        var replacement = store.activate(store.replace(first.memberId()).code(), "c", "k3", "");
        released(System.nanoTime());
        var next = new Peer(replacement, original.ready);
        assertNotEquals(a.sid, next.sid);
        assertEquals("new", next.ready.get("sessionState").asText());
        control();
        usage(1, 1, 2);
    }

    static MockResponse tool(int n) {
        return new MockResponse().setBody("""
                {"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"call%d","type":"function",
                "function":{"name":"poi_search","arguments":"{\\"query\\":\\"point%d\\"}"}}]}}]}
                """.formatted(n,n));
    }

    void threeRounds() throws Exception {
        upstream.enqueue(tool(1));
        upstream.enqueue(tool(2));
        upstream.enqueue(new MockResponse().setBody("""
                {"choices":[{"message":{"role":"assistant","content":"ok"}}]}
                """));
        a.text("one");
        assertEquals("ok", a.receive("reply").path("text").asText());
        usage(3, 0, 3);
    }

    @Test void lastUnitBlocksFollowup() throws Exception {
        threeRounds();
        upstream.enqueue(tool(3));
        a.text("two");
        assertEquals("QUOTA_EXCEEDED", a.closed.get(5, SECONDS));
        usage(4, 0, 4);
        control();
        usage(4, 1, 5);
    }

    class Preview implements NavigationRoutePreview {
        public boolean available() { return true; }
        public CompletableFuture<Result> plan(Request request) { throw new AssertionError(); }
        public CompletableFuture<Result> plan(Request request, StageGate gate) {
            var call = http.newCall(new okhttp3.Request.Builder().url(url("/map")).build());
            gate.onCancel(call::cancel);
            if (!gate.tryPaidStart()) throw new StageGate.Revoked();
            return CompletableFuture.supplyAsync(() -> {
                try (var response = call.execute()) { throw new AssertionError(); }
                catch (IOException e) { throw new CompletionException(e); }
            });
        }
    }

    @ParameterizedTest @ValueSource(strings = {"map", "pcm", "headers"})
    void revokeInFlight(String kind) throws Exception {
        var blocked = new MockResponse();
        if (kind.equals("pcm")) blocked.setBody(new okio.Buffer().writeInt(320).write(new byte[320]))
                .setHeader("Content-Length", "1024");
        else blocked.setSocketPolicy(SocketPolicy.NO_RESPONSE);
        upstream.enqueue(blocked);
        if (kind.equals("map")) {
            var path = Path.of("../../shared/fixtures/gateway-navigation-route-preview.json");
            assertTrue(a.socket.send(java.nio.file.Files.readString(path).replace("demo-1", a.sid)));
        } else a.tts(kind.equals("pcm"));
        assertNotNull(upstream.takeRequest(3, SECONDS));
        if (kind.equals("pcm")) a.receive("tts_response");
        var call = pending.get();
        assertFalse(call.isCanceled());
        control();
        released(revoke());
        assertTrue(call.isCanceled());
        usage(1, 1, 2);
    }

    @ParameterizedTest @ValueSource(ints = {10, 100})
    void travelReplay(int duplicates) throws Exception {
        threeRounds();
        var state = states.get(a.sid);
        var permit = new TurnOutputPermit("travel", "s");
        var ops = new GatewayConnection.Operations(state);
        var ref = new TurnRef(state.epoch, "travel", "s", null, 2);
        var link = (GatewayDownlink) ReflectionTestUtils.getField(gateway, "downlink");
        var completion = new TurnCompletion(state, ref, permit, link, false);
        state.owners.put(ref, new GatewayConnection.Owner(state.ctx, permit, completion, ops));
        upstream.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        var starts = new AtomicInteger();
        var call = http.newCall(new Request.Builder().url(url("/travel")).build());
        // Inject only the prepared guide. Every start frame goes through the wire and the actual gateway.
        assertTrue(ops.prepareTravel(new OperationSink.Travel() {
            @Override public com.autovoice.server.contracts.cost.CostLedger.Quote firstQuote() { return ProviderPricing.TRAVEL; }
            public CompletionStage<Void> admit() {
                starts.incrementAndGet();
                return CompletableFuture.runAsync(() -> {
                    try (var response = call.execute()) { throw new AssertionError(); }
                    catch (IOException e) { if (!call.isCanceled()) throw new CompletionException(e); }
                });
            }
            public void cancel() { call.cancel(); }
        }, () -> state.travelReady.put("travel", permit)));
        var payload = Map.of("utteranceId", "travel", "segmentId", "s");
        var timer = (ScheduledThreadPoolExecutor) ReflectionTestUtils.getField(gateway, "scheduler");
        // Keep the real shared queue. Count only handles created for this operation,
        // including any duplicate that has already been cancelled or dequeued.
        var alarms = new CopyOnWriteArrayList<ScheduledFuture<?>>();
        var observer = new ScheduledThreadPoolExecutor(1) {
            @Override public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
                var handle = timer.schedule(task, delay, unit);
                if (task instanceof GatewayStreamEndpoint.TravelTimeout timeout && timeout.operations() == ops)
                    alarms.add(handle);
                return handle;
            }
            @Override public <V> ScheduledFuture<V> schedule(Callable<V> task, long delay, TimeUnit unit) {
                return timer.schedule(task, delay, unit);
            }
            @Override public boolean remove(Runnable job) { return timer.remove(job); }
        };
        ReflectionTestUtils.setField(gateway.streamEndpoint(), "scheduler", observer);
        try {
            replayWithLateCleanup(duplicates, timer, state, payload, starts, call, alarms);
        } finally {
            ReflectionTestUtils.setField(gateway.streamEndpoint(), "scheduler", timer);
            observer.shutdownNow();
        }
    }

    private void replayWithLateCleanup(int duplicates, ScheduledThreadPoolExecutor timer, GatewayConnection state,
            Map<String, String> payload, AtomicInteger starts, okhttp3.Call call,
            List<ScheduledFuture<?>> alarms) throws Exception {
        var existing = Set.copyOf(timer.getQueue());
        var retention = (GatewayTurnRetention) ReflectionTestUtils.getField(gateway.turnCoordinator(), "retention");
        retention.schedulePermitCleanup(state, new TurnRef(state.epoch, "previous", "s", null, 1));
        var unrelated = timer.getQueue().stream().filter(job -> !existing.contains(job)).toList();
        assertFalse(unrelated.isEmpty());
        int before = frames.get();
        a.send("travel_start", payload);
        until(() -> upstream.getRequestCount() == 4);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new ArrayList<Future<Void>>();
            for (int i = 0; i < duplicates; i++) {
                if (duplicates == 10) a.send("travel_start", payload);
                else tasks.add(pool.submit(() -> { a.send("travel_start", payload); return null; }));
            }
            for (var task : tasks) task.get(3, SECONDS);
        }
        until(() -> frames.get() >= before + duplicates + 1);
        assertEquals(1, alarms.size());
        assertTrue(timer.getQueue().contains(alarms.getFirst()));
        assertFalse(unrelated.contains(alarms.getFirst()));
        assertEquals(4, upstream.getRequestCount());
        System.out.printf("duplicates=%d starts=%d timers=%d%n", duplicates, starts.get(), alarms.size());
        assertEquals(1, starts.get());
        assertEquals(1, gateway.drainStatus().get("travelProducers"));
        assertFalse(a.closed.isDone());
        usage(4, 0, 4);
        control();
        released(revoke());
        assertTrue(call.isCanceled());
        assertEquals(1, alarms.size());
        assertTrue(alarms.getFirst().isCancelled());
        assertFalse(timer.getQueue().contains(alarms.getFirst()));
        usage(4, 1, 5);
    }
}
