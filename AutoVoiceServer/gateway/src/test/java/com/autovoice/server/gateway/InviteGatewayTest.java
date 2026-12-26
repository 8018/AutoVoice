package com.autovoice.server.gateway;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.businesscatalog.speech.OperationSink;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechStream;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;

import com.autovoice.server.businesscatalog.NavigationRoutePreview;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.RealtimeChatProvider;
import com.autovoice.server.businesscatalog.speech.RealtimeChatSession;
import com.autovoice.server.businesscatalog.speech.RealtimeChatSink;

import com.autovoice.server.contracts.cost.DeviceIdentity;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.invite.*;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

import static com.autovoice.server.gateway.VoiceGatewayHandlerTest.*;
import static org.junit.jupiter.api.Assertions.*;

class InviteGatewayTest implements VoiceAccess, OnlineSpeechProvider, RealtimeChatProvider {
    private final SessionRegistry registry = new SessionRegistry();
    private final ConnectionQuota quota = new ConnectionQuota(1);
    private final Map<String, DeviceIdentity> tickets = new ConcurrentHashMap<>();
    private final Set<String> revoked = ConcurrentHashMap.newKeySet();
    private final AtomicInteger appended = new AtomicInteger();
    private final AtomicInteger cancelled = new AtomicInteger();
    private final AtomicInteger opens = new AtomicInteger();
    private final AtomicInteger tts = new AtomicInteger();
    private volatile CountDownLatch blockCheck;
    private volatile Runnable afterCharge = () -> {};
    private volatile long voice, model;
    private volatile long maxVoice = 100, maxModel = 10;
    private final VoiceGatewayHandler handler = new VoiceGatewayHandler(this, (text, ctx) -> {
        tts.incrementAndGet();
        return Reply.ofAudio("audio/wav", new byte[]{0});
    }, NluService.NONE, registry, GatewayOptions.builder().authEnabled(true)
            .authDevices(Map.of("a", "legacy")).voiceAccess(this).connectionQuota(quota).build());

    @AfterEach void close() { handler.close(); }

    @Override public DeviceIdentity consume(String ticket, String deviceId) {
        var id = tickets.remove(ticket);
        if (id == null || !id.deviceId().equals(deviceId)) throw new InviteDenied("invalid_ticket");
        return id;
    }
    @Override public boolean active(DeviceIdentity id) {
        var blocker = blockCheck;
        if (blocker != null) {
            try { blocker.await(8, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        return !revoked.contains(id.deviceId());
    }
    @Override public boolean reserve(DeviceIdentity id, String attempt,
                                     com.autovoice.server.contracts.cost.CostLedger.Quote quote) {
        return charge(id, 0, quote.modelUnits());
    }
    @Override public void settle(String attempt, com.autovoice.server.contracts.cost.CostLedger.Amount amount) {}
    @Override public synchronized boolean charge(DeviceIdentity id, long millis, long units) {
        if (!active(id) || voice + millis > maxVoice || model + units > maxModel) return false;
        voice += millis;
        model += units;
        afterCharge.run();
        return true;
    }
    @Override public String id() { return "test"; }
    @Override public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String id) {
        throw new AssertionError();
    }
    @Override public OnlineSpeechStream openStream(SessionContext ctx, String id, OnlineAudioSink out, OnlineAsrSink asr) {
        if (!OperationSink.stages(out).tryPaidStart()) throw new StageGate.Revoked();
        opens.incrementAndGet();
        return new OnlineSpeechStream() {
            public void append(byte[] pcm) { appended.addAndGet(pcm.length); }
            public void cancel() { cancelled.incrementAndGet(); }
            public CompletableFuture<OnlineSpeechResult> finish() { throw new AssertionError(); }
        };
    }
    @Override public RealtimeChatSession openRealtimeChat(SessionContext ctx, RealtimeChatSink sink) {
        opens.incrementAndGet();
        return new RealtimeChatSession() {
            public void appendAudio(byte[] pcm) { appended.addAndGet(pcm.length); }
            public void close() { cancelled.incrementAndGet(); }
        };
    }

    private void send(StubSession socket, String type, Map<String, ?> payload) throws Exception {
        handler.handleMessage(socket, new TextMessage(new ObjectMapper().writeValueAsString(
                Map.of("type", type, "payload", payload))));
    }
    private String ticket(String member, String device, long version) {
        String ticket = UUID.randomUUID().toString();
        tickets.put(ticket, new DeviceIdentity(member, device, version, "key"));
        return ticket;
    }
    private StubSession hello(String device, String token, JsonNode resume) throws Exception {
        var socket = open(handler);
        var body = new HashMap<String, Object>(Map.of("client", "test", "protocolVersion", "1.1",
                "deviceId", device, "authToken", token));
        if (resume != null) {
            body.put("sessionId", resume.get("sessionId").asText());
            body.put("resumeToken", resume.get("resumeToken").asText());
        }
        send(socket, "hello", body);
        return socket;
    }
    private static JsonNode ready(StubSession socket) throws Exception {
        return awaitType(socket, "ready").get("payload");
    }
    private static void until(BooleanSupplier done) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!done.getAsBoolean() && System.nanoTime() < end) Thread.sleep(10);
        assertTrue(done.getAsBoolean());
    }
    private static void denied(StubSession socket, String code) throws Exception {
        assertEquals(code, awaitType(socket, "error").at("/payload/code").asText());
        until(() -> socket.closeStatus != null);
    }
    @Test void telemetryIsScopedToAuthenticatedInstallation() throws Exception {
        var socket = hello("a", ticket("m", "a", 1), null);
        ready(socket);
        var records = new java.util.HashMap<String, com.autovoice.server.contracts.telemetry.TelemetryEvent>();
        var state = handler.handshake().connection(socket);
        var operation = new GatewayConnection.Operations(state);
        var sink = (com.autovoice.server.businesscatalog.speech.OperationSink) () -> operation;
        var gate = com.autovoice.server.businesscatalog.speech.OperationSink.stages(
                com.autovoice.server.businesscatalog.speech.OperationSink.documents(sink));
        assertSame(operation, gate);
        handler.afterConnectionClosed(socket, CloseStatus.NORMAL);
        state.lease = null;
        state.scopeRecorder(records::put).record("orphan", "cloud", "info", Map.of());
        var recorder = gate.scopeRecorder(records::put);
        recorder.record(" ", "cloud", "info", Map.of());
        recorder.record("same", "cloud", "info", Map.of("text", "private"));
        String id = new DeviceIdentity("m", "a", 1, "key").telemetryId("same");
        assertNotEquals(id, new DeviceIdentity("n", "b", 1, "key").telemetryId("same"));
        assertEquals(Set.of(id), records.keySet());
        assertEquals(id, records.get(id).recordId());
        assertFalse(records.get(id).payload().containsValue("private"));
    }

    @Test void revokeTtsBeforeHeaders() throws Exception { revokeRemote(false); }
    @Test void revokeTtsAfterFirstFrame() throws Exception { revokeRemote(true); }

    private void revokeRemote(boolean stream) throws Exception {
        try (var server = new okhttp3.mockwebserver.MockWebServer()) {
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0);
            var response = new okhttp3.mockwebserver.MockResponse();
            if (stream) response.setBody(new okio.Buffer().writeInt(320).write(new byte[320]))
                    .setHeader("Content-Length", "1024");
            else response.setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE);
            server.enqueue(response);
            var started = new AtomicReference<okhttp3.Call>();
            var finished = new CountDownLatch(1);
            var client = new okhttp3.OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
                    .eventListener(new okhttp3.EventListener() {
                        @Override public void callStart(okhttp3.Call call) { started.set(call); }
                        @Override public void callFailed(okhttp3.Call call, java.io.IOException failure) {
                            finished.countDown();
                        }
                        @Override public void callEnd(okhttp3.Call call) { finished.countDown(); }
                    }).build();
            var remote = com.autovoice.server.ttsgateway.TtsFixture.remote(client,
                    "http://127.0.0.1:" + server.getPort() + "/tts");
            try (var gateway = new VoiceGatewayHandler(this, remote, NluService.NONE, registry,
                    GatewayOptions.builder().voiceAccess(this).build())) {
                var socket = open(gateway);
                gateway.handleMessage(socket, new TextMessage(new ObjectMapper().writeValueAsString(Map.of(
                        "type", "hello", "payload", Map.of("client", "test", "protocolVersion", "1.1",
                                "deviceId", "a", "authToken", ticket("m", "a", 1))))));
                var sid = ready(socket).get("sessionId").asText();
                var request = new TextMessage(new ObjectMapper().writeValueAsString(Map.of("type", "tts_request",
                        "payload", Map.of("text", "test", "segmentId", "seg", "stream", stream))));
                gateway.handleMessage(socket, request);
                assertNotNull(server.takeRequest(3, TimeUnit.SECONDS));
                if (stream) awaitType(socket, "tts_response");
                var call = started.get();
                var state = gateway.handshake().connection(socket);
                assertEquals(1, finished.getCount());
                int frames = socket.sent.size();
                long start = System.nanoTime();
                revoked.add("a");
                until(() -> socket.closeStatus != null && call.isCanceled()
                        && finished.getCount() == 0 && state.independent.isEmpty()
                        && gateway.drainStatus().get("producers").equals(0));
                assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5));
                assertNull(registry.get(sid));
                assertEquals(1, model);
                assertEquals(frames, socket.sent.size());
            }
        }
    }

    @Test void revokePendingPreviewWithDuplicateAndIndependentMember() throws Exception {
        var waiting = new CompletableFuture<NavigationRoutePreview.Result>();
        var active = new AtomicInteger();
        var starts = new AtomicInteger();
        var preview = new NavigationRoutePreview() {
            @Override public boolean available() { return true; }
            @Override public CompletableFuture<Result> plan(Request request) { return fail("missing gate"); }
            @Override public CompletableFuture<Result> plan(Request request, StageGate gate) {
                starts.incrementAndGet();
                active.incrementAndGet();
                gate.onCancel(active::decrementAndGet);
                assertTrue(gate.tryPaidStart());
                return waiting;
            }
        };
        try (var gateway = new VoiceGatewayHandler(this, (text, context) -> Reply.ofAudio("audio/wav", new byte[2]),
                NluService.NONE, registry, GatewayOptions.builder().voiceAccess(this).routePreview(preview).build())) {
            var socket = open(gateway);
            var other = open(gateway);
            for (var client : List.of(socket, other)) {
                var device = client == socket ? "a" : "b";
                gateway.handleMessage(client, new TextMessage(new ObjectMapper().writeValueAsString(Map.of(
                        "type", "hello", "payload", Map.of("client", "test", "protocolVersion", "1.1",
                                "deviceId", device, "authToken", ticket(device, device, 1),
                                "capabilities", List.of("navigation_route_preview"))))));
            }
            var sid = ready(socket).get("sessionId").asText();
            ready(other);
            var state = gateway.handshake().connection(socket);
            var fixture = TestFixtures.read("gateway-navigation-route-preview.json").replace("demo-1", sid);
            gateway.handleMessage(socket, new TextMessage(fixture.replace("39.907291", "500.0")));
            awaitType(socket, "navigation_route_preview_result");
            assertEquals(0, model);
            gateway.handleMessage(socket, new TextMessage(fixture));
            gateway.handleMessage(socket, new TextMessage(fixture));
            assertEquals(1, starts.get());
            assertEquals(1, active.get());
            assertEquals(1, model);
            int frames = socket.sent.size();
            long start = System.nanoTime();
            revoked.add("a");
            until(() -> socket.closeStatus != null && waiting.isCancelled() && active.get() == 0
                    && state.independent.isEmpty() && state.routePreviewPending.get() == null);
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5));
            assertNull(registry.get(sid));
            assertFalse(waiting.complete(NavigationRoutePreview.Result.failure("route-op-1", NavigationRoutePreview.Status.NO_ROUTE)));
            assertEquals(frames, socket.sent.size());
            assertNull(other.closeStatus);
            assertNull(state.beginIndependent("late"));
        }
    }

    @Test void timedOutNavigationCannotAffectReusedOperationId() throws Exception {
        var socket = hello("a", ticket("m", "a", 1), null);
        ready(socket);
        var owner = handler.handshake().connection(socket);
        var old = owner.beginIndependent("query:test");
        var stale = new CompletableFuture<String>();
        var delivered = new CompletableFuture<Throwable>();
        var cancels = new AtomicInteger();
        old.onCancel(cancels::incrementAndGet);
        old.navigate(new GatewayDrain(), () -> stale, (value, failure) -> delivered.complete(failure));
        assertInstanceOf(TimeoutException.class, delivered.get(9, TimeUnit.SECONDS));
        assertTrue(stale.isCancelled());
        assertEquals(1, cancels.get());
        var fresh = owner.beginIndependent("query:test");
        assertFalse(stale.complete("late"));
        old.close();
        assertFalse(old.tryPaidStart());
        assertTrue(fresh.tryStart());
        assertEquals(0, model);
        fresh.close();
        assertTrue(owner.independent.isEmpty());
    }

    @Test void disconnectDuringPrechargeRetainsUnitButNeverLaunches() throws Exception {
        var socket = hello("a", ticket("m", "a", 1), null);
        ready(socket);
        var owner = handler.handshake().connection(socket);
        var operation = owner.beginIndependent("preview:test");
        var cancelled = new AtomicInteger();
        operation.onCancel(cancelled::incrementAndGet);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        afterCharge = () -> {
            entered.countDown();
            try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
            catch (InterruptedException failure) { throw new AssertionError(failure); }
        };
        var admitted = CompletableFuture.supplyAsync(operation::tryPaidStart);
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            handler.afterConnectionClosed(socket, CloseStatus.NORMAL);
            assertEquals(1, cancelled.get());
        } finally {
            release.countDown();
        }
        assertFalse(admitted.get(2, TimeUnit.SECONDS));
        operation.close();
        assertEquals(1, cancelled.get());
        assertTrue(owner.independent.isEmpty());
        assertEquals(1, model);
    }

    @Test void onlyFreshTicketCanResumeSameNonemptyOwner() throws Exception {
        denied(hello("a", "legacy", null), "BAD_AUTH");
        denied(hello("b", ticket("m", "a", 1), null), "BAD_AUTH");
        String first = ticket("m", "a", 1);
        var socket = hello("a", first, null);
        var prior = ready(socket);
        denied(hello("a", first, prior), "BAD_AUTH");
        denied(hello("b", ticket("m", "b", 2), prior), "TOO_MANY_CONNECTIONS");
        assertEquals(1, quota.activeFor("m"));
        handler.afterConnectionClosed(socket, CloseStatus.NORMAL);
        handler.afterConnectionClosed(socket, CloseStatus.NORMAL);
        assertEquals(0, quota.activeFor("m"));
        denied(hello("a", ticket("other", "a", 1), prior), "SESSION_RECOVER_DENIED");
        denied(hello("a", ticket("m", "a", 2), prior), "SESSION_RECOVER_DENIED");
        denied(hello("b", ticket("m", "b", 1), prior), "SESSION_RECOVER_DENIED");
        var blank = registry.create("en");
        denied(hello("a", ticket("m", "a", 1), new ObjectMapper().valueToTree(Map.of(
                "sessionId", blank.sessionId(), "resumeToken", blank.resumeToken()))), "SESSION_RECOVER_DENIED");
        var resumed = hello("a", ticket("m", "a", 1), prior);
        assertEquals("resumed", ready(resumed).get("sessionState").asText());
        send(resumed, "hello", Map.of("client", "test", "protocolVersion", "1.1"));
        until(() -> resumed.closeStatus != null);
        assertEquals(0, quota.activeFor("m"));
    }
    @Test void failedChecksAndMissingCredentialsReleaseSlots() throws Exception {
        var missing = open(handler);
        send(missing, "hello", Map.of("client", "test", "protocolVersion", "1.1"));
        denied(missing, "BAD_AUTH");
        assertEquals(0, quota.activeFor(""));
        revoked.add("a");
        denied(hello("a", ticket("m", "a", 1), null), "DEVICE_REVOKED");
        var socket = hello("b", ticket("m", "b", 2), null);
        var sid = ready(socket).get("sessionId").asText();
        blockCheck = new CountDownLatch(1);
        try {
            until(() -> socket.closeStatus != null);
            assertEquals("ACCESS_UNAVAILABLE", socket.closeStatus.getReason());
            assertEquals(0, quota.activeFor("m"));
            assertNull(registry.get(sid));
        } finally {
            blockCheck.countDown();
        }
    }
    @Test void noPreHelloOrUnpaidProviderCalls() throws Exception {
        var early = open(handler);
        send(early, "tts_request", Map.of("text", "test"));
        until(() -> early.closeStatus != null);
        maxModel = 0;
        var socket = hello("a", ticket("m", "a", 1), null);
        ready(socket);
        send(socket, "tts_request", Map.of("text", "test"));
        until(() -> socket.closeStatus != null);
        assertEquals("QUOTA_EXCEEDED", socket.closeStatus.getReason());
        assertEquals(0, tts.get());
        var chat = hello("a", ticket("m", "a", 1), null);
        var sid = ready(chat).get("sessionId").asText();
        send(chat, "chat_start", Map.of("sessionId", sid));
        until(() -> chat.closeStatus != null);
        var voice = hello("a", ticket("m", "a", 1), null);
        var captureId = ready(voice).get("sessionId").asText();
        handler.handleMessage(voice, new TextMessage(audioStartWithUtteranceId(captureId, "seg", "turn")));
        until(() -> voice.closeStatus != null);
        assertEquals(0, opens.get());
    }
    @Test void roundsPcmCumulativelyAndNeverAppendsOverQuota() throws Exception {
        maxVoice = 1;
        var socket = hello("a", ticket("m", "a", 1), null);
        var sid = ready(socket).get("sessionId").asText();
        handler.handleMessage(socket, new TextMessage(audioStartWithUtteranceId(sid, "seg", "turn")));
        handler.handleMessage(socket, new BinaryMessage(new byte[1]));
        handler.handleMessage(socket, new BinaryMessage(new byte[31]));
        handler.handleMessage(socket, new BinaryMessage(new byte[1]));
        until(() -> socket.closeStatus != null && cancelled.get() > 0);
        assertEquals(32, appended.get());
        assertEquals(1, voice);
        assertEquals(1, model);
    }
    @Test void idleRevocationClosesChatAndCaptureWithoutAffectingOtherMember() throws Exception {
        var socket = hello("a", ticket("m", "a", 1), null);
        var sid = ready(socket).get("sessionId").asText();
        var other = hello("b", ticket("n", "b", 1), null);
        ready(other);
        var capture = hello("c", ticket("k", "c", 1), null);
        String captureId = ready(capture).get("sessionId").asText();
        handler.handleMessage(capture, new TextMessage(audioStartWithUtteranceId(captureId, "seg", "turn")));
        send(socket, "chat_start", Map.of("sessionId", sid, "chatId", UUID.randomUUID().toString()));
        awaitType(socket, "chat_ready");
        handler.handleMessage(socket, new BinaryMessage(new byte[64]));
        assertEquals(2, model);
        assertEquals(2, voice);
        assertEquals(64, appended.get());
        revoked.addAll(List.of("a", "c"));
        until(() -> socket.closeStatus != null && capture.closeStatus != null && cancelled.get() >= 2);
        assertEquals("DEVICE_REVOKED", socket.closeStatus.getReason());
        assertNull(registry.get(sid));
        assertNull(registry.get(captureId));
        assertNull(other.closeStatus);
        assertEquals(1, quota.activeFor("n"));
    }
}
