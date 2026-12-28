package com.autovoice.server.gateway;

import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.cost.CostLedger.Service;
import com.autovoice.server.contracts.AttemptTicket;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.businesscatalog.PendingSpeech;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.businesscatalog.speech.RealtimeChatProvider;
import com.autovoice.server.businesscatalog.speech.RealtimeChatSession;
import com.autovoice.server.businesscatalog.speech.RealtimeChatSink;
import com.autovoice.server.contracts.SessionContext;
import org.springframework.web.socket.WebSocketSession;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

final class RealtimeChatBridge implements AutoCloseable {
    static final String CAPABILITY = "realtime_chat_v1";
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(RealtimeChatBridge.class);
    private final GatewayConnection connection;
    private final WebSocketSession webSocket;
    private final RealtimeChatProvider provider;
    private final boolean standalone;
    private final GatewayDownlink downlink;
    private final ScheduledExecutorService scheduler;
    private final AtomicLong responseSequence = new AtomicLong();
    // Bounded replay cache on a physical connection. Callback guards always use object identity.
    private final java.util.LinkedHashSet<UUID> consumed = new java.util.LinkedHashSet<>();
    private boolean rejectedAudio;
    private volatile boolean negotiated;
    private volatile Generation current;
    private volatile GatewayDownlink.ChatOwner latest;

    // Only the last admitted voice turn can acquire a grant. An immediate peer response
    // during the transport write waits for its receipt without blocking the writer.
    private TurnRef candidate;
    private boolean writing;
    private String pending;
    private String device;
    private String sessionId;
    private long issued;
    private ScheduledFuture<?> expiry;

    RealtimeChatBridge(GatewayConnection connection, GatewayDownlink downlink,
                       com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider online,
                       RealtimeChatProvider standalone, ScheduledExecutorService scheduler) {
        this.connection = connection;
        this.webSocket = connection.session;
        this.downlink = downlink;
        this.scheduler = scheduler;
        this.standalone = standalone != null;
        provider = standalone != null ? standalone : online instanceof RealtimeChatProvider legacy ? legacy : null;
    }

    boolean standalone() { return standalone; }
    boolean negotiated() { return negotiated; }
    void negotiate(java.util.List<?> offered) { negotiated = standalone && offered.contains(CAPABILITY); }

    static boolean entry(SegmentPipeline.SegmentResult result) {
        return !result.streamed() && result.audio() == null && result.intent() != null
                && "conversation".equals(result.intent().domain()) && "enter_chat".equals(result.intent().intent());
    }

    synchronized void admitted(TurnRef ref) {
        if (!negotiated) return;
        revoke();
        if (ref.requestId() == null) candidate = ref;
    }

    synchronized void cancel(String segment) {
        if (candidate != null && segment.equals(candidate.segmentId())) revoke();
    }

    private void revoke() {
        if (expiry != null) expiry.cancel(false);
        expiry = null;
        candidate = null;
        writing = false;
        pending = null;
    }

    synchronized void writing(TurnRef ref) {
        if (candidate != ref || connection.closed) return;
        writing = true;
        device = connection.deviceId;
        sessionId = connection.ctx.sessionId();
    }

    private boolean valid(TurnRef ref) {
        return ref != null && candidate == ref && connection.epoch == ref.epoch()
                && !connection.closed && downlink.current(connection.writer)
                && Objects.equals(device, connection.deviceId) && connection.ctx.sessionId().equals(sessionId);
    }

    synchronized void delivered(TurnRef ref, OutboundFrame.Result receipt) {
        if (candidate != ref || !writing) return;
        writing = false;
        if (receipt != OutboundFrame.Result.WRITTEN || !valid(ref)) {
            revoke();
            return;
        }
        issued = System.nanoTime();
        expiry = scheduler.schedule(() -> {
            synchronized (this) { if (candidate == ref) revoke(); }
        }, 10, TimeUnit.SECONDS);
        LOG.info("chat entry_written epoch={} session={} turn={}", connection.epoch, tag(sessionId), tag(ref.utteranceId()));
        if (pending != null) start(Map.of("sessionId", sessionId, "chatId", pending));
    }

    synchronized boolean rejectOrdinary(boolean audio) {
        if (!standalone || current == null && pending == null) return false;
        // Until audio_end, untagged bytes may belong to the rejected business recording.
        if (audio) rejectedAudio = true;
        return true;
    }

    synchronized boolean endRejectedAudio(Object session) {
        if (!rejectedAudio || !Objects.equals(session, sessionId)) return false;
        rejectedAudio = false;
        return true;
    }

    private static boolean uuid(String id) {
        if (id == null || id.length() != 36) return false;
        try { return UUID.fromString(id).toString().equalsIgnoreCase(id); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    void reject(String id) {
        String code = negotiated ? "CHAT_CONNECT_FAILED" : "CHAT_UNSUPPORTED";
        downlink.sendError(webSocket, connection.ctx, code, "realtime chat unavailable or unauthorized",
                null, uuid(id) ? id : null);
    }

    synchronized void start(Map<String,Object> request) {
        SessionContext snapshot = connection.ctx;
        String id = request.get("chatId") instanceof String value ? value : null;
        if (connection.closed) return;
        if (snapshot == null || !snapshot.sessionId().equals(request.get("sessionId")) || provider == null
                || standalone && (!negotiated || !uuid(id))) {
            reject(id);
            return;
        }
        if (id == null || id.isBlank()) id = UUID.randomUUID().toString();
        if (current != null) {
            if (current.chatId.equals(id)) return;
            if (standalone) { reject(id); return; }
            retire(current, "replace");
        }
        String turn = "-";
        if (standalone) {
            if (!valid(candidate) || consumed.contains(UUID.fromString(id))) { reject(id); return; }
            if (writing) {
                if (pending == null || pending.equals(id)) pending = id;
                else reject(id);
                return;
            }
            if (expiry == null || System.nanoTime() - issued >= TimeUnit.SECONDS.toNanos(10)) {
                reject(id);
                return;
            }
            turn = tag(candidate.utteranceId());
            consumed.add(UUID.fromString(id));
            if (consumed.size() > 1024) consumed.removeFirst();
            revoke();
        }
        Generation generation = new Generation(id, turn);
        latest = generation.owner;
        current = generation;
        trace(generation, "start");
        downlink.drain.observe(generation.finished);
        generation.task = new FutureTask<>(() -> open(snapshot, generation), null);
        Thread.ofVirtual().name("gateway-chat-open").start(generation.task);
    }

    synchronized boolean appendIfActive(byte[] pcm) {
        Generation generation = current;
        if (generation == null) return false;
        if (generation.graceful || rejectedAudio || !live(generation) || pcm.length == 0) return true;
        if (!generation.ready) {
            // The peer can see chat_ready before transport.send returns. Only buffer
            // during that write, never while opening or queued behind other frames.
            if (generation.writingReady) {
                if (room(generation, pcm) && connection.chargeAudio(pcm.length) && live(generation)) {
                    buffer(generation, pcm);
                }
            }
            return true;
        }
        if (connection.chargeAudio(pcm.length) && live(generation)) append(generation, pcm);
        return true;
    }

    private boolean room(Generation generation, byte[] pcm) {
        if (generation.pendingAudio.size() < 64 && pcm.length <= 64 * 1024 - generation.pendingBytes) return true;
        fail(generation, "CHAT_STREAM_FAILED");
        return false;
    }

    private void buffer(Generation generation, byte[] pcm) {
        generation.pendingAudio.addLast(pcm); // onBinary transferred ownership
        generation.pendingBytes += pcm.length;
    }

    private synchronized void drain(Generation generation) {
        if (!generation.ready) return;
        while (!generation.pendingAudio.isEmpty() && live(generation) && !generation.graceful) {
            byte[] pcm = generation.pendingAudio.getFirst();
            if (generation.budget != null && !generation.budget.accept(pcm.length)) break;
            generation.pendingAudio.removeFirst();
            generation.pendingBytes -= pcm.length;
            sendAudio(generation, pcm);
        }
    }

    private void append(Generation generation, byte[] pcm) {
        if (!generation.pendingAudio.isEmpty() ||
                generation.budget != null && !generation.budget.accept(pcm.length)) {
            if (room(generation, pcm)) buffer(generation, pcm);
        } else sendAudio(generation, pcm);
    }

    private void sendAudio(Generation generation, byte[] pcm) {
        try {
            generation.session.appendAudio(pcm);
            if (++generation.frames == 1) trace(generation, "first_uplink");
        } catch (RuntimeException failure) {
            fail(generation, "CHAT_STREAM_FAILED");
        }
    }

    synchronized void finish(Map<String,Object> request) {
        String id = request.get("chatId") instanceof String value ? value : null;
        if (connection.ctx == null || !connection.ctx.sessionId().equals(request.get("sessionId"))
                || standalone && (!negotiated || !uuid(id))) {
            reject(id);
            return;
        }
        if (id != null && id.equals(pending)) {
            rejectedAudio = false;
            revoke();
        }
        if (current != null && (id == null || current.chatId.equals(id))) retire(current, "finish");
    }

    @Override public synchronized void close() {
        revoke();
        if (current != null) retire(current, "disconnect");
        consumed.clear();
        latest = null;
    }

    private void open(SessionContext snapshot, Generation generation) {
        try {
            if (!live(generation)) return;
            if (connection.invited || connection.lease != null) {
                generation.budget = new ChatBudget(quote -> {
                    if (!live(generation)) throw new StageGate.Revoked();
                    AttemptTicket ticket = connection.reserve(quote);
                    if (!live(generation)) throw new StageGate.Revoked();
                    return ticket;
                });
                generation.budget.begin(Service.CHAT_OPEN);
                var renewal = scheduler.scheduleAtFixedRate(() -> Thread.startVirtualThread(() -> {
                    try {
                        generation.budget.begin(Service.CHAT_RENEW);
                        drain(generation);
                    } catch (RuntimeException failure) {
                        synchronized (this) { fail(generation, "CHAT_STREAM_FAILED"); }
                    }
                }), 60, 60, TimeUnit.SECONDS);
                generation.finished.whenComplete((ignored, failure) -> renewal.cancel(false));
            }
            if (!live(generation)) return;
            var session = Objects.requireNonNull(provider.openRealtimeChat(snapshot, sink(generation)));
            synchronized (this) {
                if (!live(generation)) {
                    closeQuietly(session);
                    return;
                }
                generation.session = session;
                trace(generation, "upstream_confirmed");
                downlink.bind(connection.writer, generation.owner, () -> {
                    synchronized (this) {
                        if (!live(generation)) return OutboundFrame.Claim.DROP_STALE;
                        generation.writingReady = true;
                        return OutboundFrame.Claim.SEND;
                    }
                }, receipt -> {
                    synchronized (this) {
                        if (!live(generation)) return;
                        generation.writingReady = false;
                        if (receipt == OutboundFrame.Result.WRITTEN) {
                            generation.ready = true;
                            trace(generation, "ready");
                            drain(generation);
                        } else retire(generation, "ready_failed");
                    }
                }, false).send(webSocket, "chat_ready", Map.of(
                        "sessionId", snapshot.sessionId(), "chatId", generation.chatId));
            }
        } catch (RuntimeException failure) {
            synchronized (this) { fail(generation, "CHAT_CONNECT_FAILED"); }
        }
    }

    private boolean live(Generation generation) {
        return current == generation && !connection.closed && downlink.current(connection.writer);
    }

    private GatewayDownlink output(Generation generation) {
        return downlink.guarded(connection.writer, generation.owner, () -> live(generation));
    }

    private synchronized void emitIfLive(Generation generation, Runnable send) {
        if (live(generation) && generation.ready && !generation.graceful) send.run();
    }

    private RealtimeChatSink sink(Generation generation) {
        return new RealtimeChatSink() {
            @Override public boolean metered() { return generation.budget != null; }

            @Override public AttemptTicket reserveResponse() {
                if (!live(generation)) throw new StageGate.Revoked();
                return metered() ? generation.budget.response() : AttemptTicket.FREE;
            }

            private String responseSegment;
            private boolean responseStarted;
            private PendingSpeech pending = new PendingSpeech();

            private String responseSegment() {
                if (responseSegment == null) {
                    responseSegment = "chat-" + responseSequence.incrementAndGet();
                }
                return responseSegment;
            }

            @Override public void onUserSpeechStarted() {
                emitIfLive(generation, () -> {
                    pending = new PendingSpeech();
                    responseSegment = null;
                    responseStarted = false;
                    SessionContext value = connection.ctx;
                    if (value != null) {
                        output(generation).send(webSocket, "chat_speech_started",
                                Map.of("sessionId", value.sessionId(), "chatId", generation.chatId));
                    }
                });
            }

            @Override public void onUserTranscript(String text, boolean isFinal) {
                if (text == null || text.isBlank()) return;
                emitIfLive(generation, () -> {
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("text", text);
                    payload.put("isFinal", isFinal);
                    payload.put("chat", true);
                    payload.put("chatId", generation.chatId);
                    output(generation).send(webSocket, "asr_partial", payload);
                });
            }

            @Override public void onStart(int sampleRate, int channels, String encoding) {
                emitIfLive(generation, () -> {
                    responseStarted = true;
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("segmentId", responseSegment());
                    payload.put("mime", "audio/pcm");
                    payload.put("sampleRate", sampleRate);
                    payload.put("channels", channels);
                    payload.put("encoding", encoding);
                    payload.put("chat", true);
                    payload.put("chatId", generation.chatId);
                    output(generation).send(webSocket, "audio_reply_start", payload);
                });
            }

            @Override public void onChunk(byte[] pcm) {
                if (pcm != null && pcm.length > 0) emitIfLive(generation, () -> pending.chunk(pcm));
            }

            @Override public void onReplyText(String text, boolean isFinal) {
                if (text != null && !text.isBlank()) emitIfLive(generation, () -> pending.text(text, isFinal));
            }

            @Override public void onComplete(String text, Intent intent, String asrText) {
                emitIfLive(generation, () -> {
                    // A chat adapter has no independent grant, even if its transcript claims one.
                    if (!responseStarted) onStart(24_000, 1, "pcm_s16le");
                    var response = pending;
                    pending = new PendingSpeech();
                    response.deliver(checkedOutput, text, intent, "");
                });
            }

            private final OnlineAudioSink checkedOutput = new OnlineAudioSink() {
                @Override public void onChunk(byte[] pcm) {
                    output(generation).sendBinary(webSocket, pcm);
                }

                @Override public void onReplyText(String text, boolean isFinal) {
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("segmentId", responseSegment());
                    payload.put("text", text);
                    payload.put("isFinal", isFinal);
                    payload.put("chat", true);
                    payload.put("chatId", generation.chatId);
                    output(generation).send(webSocket, "reply_partial", payload);
                }

                @Override public void onComplete(String text, Intent intent, String asrText) {
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("segmentId", responseSegment());
                    payload.put("chat", true);
                    payload.put("chatId", generation.chatId);
                    if (text != null && !text.isBlank()) payload.put("speakText", text);
                    boolean exit = intent != null && "conversation".equals(intent.domain())
                            && "exit_chat".equals(intent.intent());
                    if (exit) {
                        payload.put("intent", intent);
                        generation.graceful = true;
                        downlink.bind(connection.writer, generation.owner, () -> live(generation)
                                ? OutboundFrame.Claim.SEND : OutboundFrame.Claim.DROP_STALE, receipt -> {
                            synchronized (RealtimeChatBridge.this) {
                                retire(generation, "exit_" + receipt);
                            }
                        }, false).send(webSocket, "audio_reply_end", payload);
                    } else output(generation).send(webSocket, "audio_reply_end", payload);
                    responseSegment = null;
                    responseStarted = false;
                }
            };

            @Override public void onError(Throwable failure) {
                synchronized (RealtimeChatBridge.this) { fail(generation, "CHAT_STREAM_FAILED"); }
            }

            @Override public void onSessionClosed(Throwable failure) {
                synchronized (RealtimeChatBridge.this) {
                    fail(generation, failure == null ? "CHAT_STREAM_CLOSED" : "CHAT_STREAM_FAILED");
                }
            }
        };
    }

    private void fail(Generation generation, String code) {
        if (!live(generation) || generation.graceful) return;
        retire(generation, code);
        downlink.guarded(connection.writer, generation.owner, () -> latest == generation.owner)
                .sendError(webSocket, connection.ctx, code, "realtime chat ended", null, generation.chatId);
    }

    private void retire(Generation generation, String reason) {
        if (current != generation) return;
        current = null;
        rejectedAudio = false;
        generation.pendingAudio.clear();
        generation.owner.finished = true;
        if (standalone && generation.session == null) generation.task.cancel(true);
        if (generation.session != null) closeQuietly(generation.session);
        generation.finished.complete(null);
        trace(generation, reason);
    }

    private static String tag(String value) {
        return Integer.toHexString(value.hashCode());
    }

    private void trace(Generation generation, String event) {
        LOG.info("chat event={} epoch={} session={} turn={} chat={} elapsedMs={} frames={}",
                event, connection.epoch, tag(connection.ctx.sessionId()), generation.turn, tag(generation.chatId),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - generation.started), generation.frames);
    }

    private static void closeQuietly(RealtimeChatSession session) {
        try { session.close(); }
        catch (RuntimeException ignored) { }
    }

    private static final class Generation {
        final CompletableFuture<Void> finished = new CompletableFuture<>();
        final String chatId;
        final String turn;
        final GatewayDownlink.ChatOwner owner = new GatewayDownlink.ChatOwner();
        final long started = System.nanoTime();
        FutureTask<Void> task;
        boolean graceful;
        boolean writingReady;
        final ArrayDeque<byte[]> pendingAudio = new ArrayDeque<>();
        int pendingBytes;
        boolean ready;
        int frames;
        ChatBudget budget;
        RealtimeChatSession session;

        Generation(String chatId, String turn) {
            this.chatId = chatId;
            this.turn = turn;
        }
    }
}
