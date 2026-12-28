package com.autovoice.server.gateway;

import com.autovoice.server.contracts.invite.ProviderPricing;
import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.AttemptTicket;
import com.autovoice.server.contracts.StageGate;

import com.autovoice.server.arbitration.DecisionSink;
import com.autovoice.server.arbitration.RaceArbiter;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;
import com.autovoice.server.arbitration.CloudArbiterEvent;
import com.autovoice.server.arbitration.DecisionEntry;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.OperationSink;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechStream;
import com.autovoice.server.businesscatalog.speech.RealtimeChatProvider;
import com.autovoice.server.businesscatalog.context.RequestLocation;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.invite.InviteRecorder;
import com.autovoice.server.contracts.cost.DeviceIdentity;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import org.springframework.web.socket.WebSocketSession;

import java.io.ByteArrayOutputStream;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 每连接状态：握手协商结果、会话上下文、轮次槽、输出许可、流资源与连接级串行工作线程。
 *
 * <p>状态对象由 {@link GatewayHandshakeHandler} 的接入表持有；拆除连接时
 * {@link #close()} 负责释放本连接拥有的上游资源（识别流、新闻流、连接工作线程等）。
 * 协议解释分别由握手、轮次协调与流式端点三个协作者完成。</p>
 */
final class GatewayConnection {

    private static final AtomicInteger CONN_SEQ = new AtomicInteger();

    /** 本连接 WS 会话（B5：pending 占位消息经此下发，eventSink 异步回调需要）。 */
    final WebSocketSession session;
    final Object dialogueGate = new Object();
    volatile boolean closed;
    volatile VoiceLease lease;
    volatile boolean ready;
    final java.util.concurrent.atomic.AtomicBoolean helloStarted = new java.util.concurrent.atomic.AtomicBoolean();

    boolean invited;

    TelemetryRecorder scopeRecorder(TelemetryRecorder downstream) {
        var current = lease;
        return current == null && !invited ? downstream
                : InviteRecorder.bind(downstream, current == null ? null : current.identity());
    }

    AttemptTicket reserve(AttemptTicket.Reservation quote) {
        var current = lease;
        if (closed || (invited && current == null)) throw new StageGate.Revoked();
        var ticket = current == null ? AttemptTicket.FREE : current.reserve(quote);
        if (closed || lease != current) throw new StageGate.Revoked();
        return ticket;
    }

    boolean chargeModel(CostLedger.Service service) {
        try {
            reserve(new CostLedger.Quote(service, 100_000_000L, 1));
            return true;
        } catch (StageGate.Revoked denied) {
            return false;
        }
    }

    boolean chargeAudio(int bytes) {
        return !closed && (lease == null || lease.audio(bytes));
    }
    volatile boolean rejecting;
    volatile boolean dialogueNegotiated;
    GatewayNavigationGuards.Negotiated navigation;
    boolean dialogueHandshakeDone;
    boolean terminalOffered;
    volatile boolean turnTerminal;
    final long safetyTimeoutMs;
    boolean conversationScoped;
    /** task_context_v1 negotiated for this connection; frozen on the first hello. */
    boolean taskContext;
    /** Generic task contexts owned by this connection; discarded on disconnect/close. */
    final GatewayTaskContexts taskContexts = new GatewayTaskContexts();
    final Object scopeLock = new Object();
    volatile SessionContext activeConversation;
    boolean requestMemory;
    boolean turnContext;
    boolean navigationEdit;
    final AtomicInteger dialoguePending = new AtomicInteger();

    /** D10a:当前占用配额的主体(未握手为空串,握手认证后迁移到设备标识)。 */
    volatile String quotaSubject = "";
    /** D10a:hello 截止的绝对时刻。 */
    volatile long helloDeadlineNanos;
    /** D10b:本连接下行预算(慢客户端保护)。 */
    GatewayDownlink.WriterHandle writer;

    /** 本连接串行工作线程（M2 / JDK 21 虚拟线程）：audio_end 后的段处理按连接 FIFO 串行执行，不占 OS 线程与 WS 消息线程。 */
    final ExecutorService connExecutor = Executors.newSingleThreadExecutor(
            Thread.ofVirtual().name("gateway-conn-", CONN_SEQ.incrementAndGet()).factory());
    final AtomicReference<String> routePreviewPending = new AtomicReference<>();
    final ConcurrentMap<Object, GatewayOperation> independent = new ConcurrentHashMap<>();

    GatewayOperation beginIndependent(Object key) {
        var operation = new GatewayOperation(this, key, lease);
        if (closed || independent.putIfAbsent(key, operation) != null) return null;
        // A detach may have completed its sweep just before insertion.
        if (operation.tryStart()) return operation;
        operation.close();
        return null;
    }
    private static final AtomicLong EPOCHS = new AtomicLong();
    final long epoch = EPOCHS.incrementAndGet();
    final TurnAdmission<GatewayTurnCoordinator.Pending> turns;
    final ConcurrentMap<TurnRef, Owner> owners = new ConcurrentHashMap<>();
    record Owner(SessionContext context, TurnOutputPermit permit, TurnCompletion completion,
                 Operations operations) {
        Owner { operations.permit = permit; }
        java.util.function.BooleanSupplier release() { return operations::release; }
    }

    /** Revocation and registration can arrive in either order. Run external code outside the monitor. */
    static final class Operations implements OperationSink.Authority {
        // Pending provider callbacks may outlive the transport. A cleared reference
        // must never acquire the privileges of an unbound test or revoked sentinel.
        private final java.lang.ref.WeakReference<GatewayConnection> connection;
        private final DeviceIdentity identity;
        private final boolean invited;

        Operations() { connection = null; identity = null; invited = false; }

        Operations(GatewayConnection connection) {
            this.connection = new java.lang.ref.WeakReference<>(java.util.Objects.requireNonNull(connection));
            var current = connection.lease;
            identity = current == null ? null : current.identity();
            invited = current != null || connection.invited;
        }

        @Override public TelemetryRecorder scopeRecorder(TelemetryRecorder downstream) {
            return invited ? InviteRecorder.bind(downstream, identity) : downstream;
        }

        private boolean connected() {
            if (connection == null) return true;
            var current = connection.get();
            return current != null && !current.closed;
        }

        @Override public boolean isMetered() { return invited; }

        @Override public AttemptTicket reserve(AttemptTicket.Reservation quote) {
            start();
            if (connection == null) return AttemptTicket.FREE;
            var current = connection.get();
            if (current == null || (invited && (identity == null || current.lease == null
                    || !identity.equals(current.lease.identity())))) throw new StageGate.Revoked();
            var ticket = current.reserve(quote);
            start();
            return ticket;
        }

        @Override public boolean tryPaidStart() {
            try {
                reserve(new CostLedger.Quote(CostLedger.Service.OTHER, 100_000_000L, 1));
                return true;
            } catch (StageGate.Revoked denied) {
                return false;
            }
        }

        @Override public AutoCloseable onCancel(Runnable cancel) {
            Runnable registration = cancel::run;
            synchronized (this) {
                if (actions != null) {
                    actions.add(registration);
                    return () -> {
                        synchronized (this) {
                            if (actions != null) actions.remove(registration);
                        }
                    };
                }
            }
            cleanup(registration);
            return () -> {};
        }

        private TurnOutputPermit permit;
        private volatile TurnDeadline deadline;
        private OperationSink.Travel travel;
        private volatile java.util.concurrent.CompletableFuture<Void> document;

        void bindDeadline(TurnDeadline value) { deadline = value; }
        TurnDeadline deadline() { return deadline; }
        @Override public java.util.OptionalLong remainingNanos() {
            var bound = deadline;
            return bound == null ? java.util.OptionalLong.empty() : java.util.OptionalLong.of(bound.remainingNanos());
        }

        @Override public synchronized boolean active() {
            // The alarm may run late. A client-admitted document has its own lifetime.
            return actions != null && connected() && permit.allowsOutput()
                    && (document != null ? !document.isDone() : deadline == null || deadline.remainingNanos() > 0);
        }

        // A travel ticket extends only the document lifetime, never the model deadline.
        @Override public synchronized boolean tryStart() {
            return actions != null && connected() && permit.tryStart(deadline);
        }

        @Override public synchronized boolean commit(Runnable change) {
            return active() && permit.commitLocal(change);
        }

        @Override public synchronized boolean prepareTravel(OperationSink.Travel operation, Runnable register) {
            if (travel != null || document != null) return false;
            return commit(() -> {
                register.run();
                travel = operation;
                actions.add(operation::cancel);
            });
        }

        // One immutable claim per turn. A terminal document is never eligible for a replay.
        synchronized java.util.concurrent.CompletableFuture<Void> claimTravel() {
            if (actions == null || document != null || !permit.allowsOutput()) return null;
            document = new java.util.concurrent.CompletableFuture<>();
            return document;
        }

        void finishDocument() {
            var current = document;
            if (current != null) current.complete(null);
        }

        synchronized boolean documentActive() {
            return document != null && !document.isDone() && actions != null && permit.allowsOutput();
        }

        synchronized AttemptTicket.Reservation travelQuote() {
            return travel != null ? travel.firstQuote()
                    : ProviderPricing.TRAVEL;
        }

        java.util.concurrent.CompletionStage<Void> admitTravel(Runnable legacy,
                                                               java.util.function.BooleanSupplier nextAttempt) {
            return admitTravel(legacy, AttemptTicket.FREE, quote -> {
                if (!nextAttempt.getAsBoolean()) throw new StageGate.Revoked();
                return AttemptTicket.FREE;
            });
        }

        java.util.concurrent.CompletionStage<Void> admitTravel(Runnable legacy, AttemptTicket first,
                java.util.function.Function<AttemptTicket.Reservation, AttemptTicket> reserve) {
            OperationSink.Travel operation;
            synchronized (this) {
                if (!documentActive()) return java.util.concurrent.CompletableFuture.completedFuture(null);
                operation = travel;
            }
            if (operation != null) return operation.admit(first, reserve);
            // Legacy providers signal exit only by a document terminal or loss of the permit.
            legacy.run();
            return document;
        }

        @Override public void accept(Runnable action) { bind(action); }

        private java.util.List<Runnable> actions = new java.util.ArrayList<>();
        private boolean cancelled;

        void bind(Runnable action) {
            synchronized (this) {
                if (actions != null) actions.add(action);
                if (!cancelled) return;
            }
            cleanup(action);
        }

        boolean release() {
            OperationSink.Travel prepared;
            synchronized (this) {
                actions = null;
                prepared = travel;
                travel = null;
            }
            // A late start can overlap eviction of the finished turn from the cache.
            finishDocument();
            if (prepared != null) cleanup(prepared::cancel);
            return true;
        }

        void cancel() {
            java.util.List<Runnable> pending;
            synchronized (this) {
                if (actions == null) return;
                pending = actions;
                actions = null;
                travel = null;
                cancelled = true;
            }
            finishDocument();
            pending.forEach(GatewayConnection::cleanup);
        }
    }

    void cancelProvider(Owner owner) {
        if (owner != null) owner.operations().cancel();
    }

    void revoke(TurnAdmission.Transition<GatewayTurnCoordinator.Pending> change) {
        for (var action : change.actions()) {
            var ref = action.ref();
            travelReady.remove(ref.utteranceId(), action.permit());
            cancelProvider(owners.get(ref));
        }
    }

    boolean newsEnabled;
    final ConcurrentMap<String, NewsStreamEndpoint> news = new ConcurrentHashMap<>();
    final ConcurrentMap<String, TurnOutputPermit> travelReady = new ConcurrentHashMap<>();
    record Processing(RaceArbiter arbiter, SegmentPipeline pipeline, Queue<DecisionEntry> decisions) {}
    final java.util.function.Function<GatewayTurnCoordinator.SegmentWork, Processing> processing;
    // Admission errors omit utteranceId. Match the fields the receiver actually sees.
    boolean ownsCorrelation(String segment, String request) {
        if (segment == null) return false;
        synchronized (turns) {
            for (var entry : owners.entrySet()) {
                var ref = entry.getKey();
                if (ref.epoch() == epoch && segment.equals(ref.segmentId())
                        && java.util.Objects.equals(request, ref.requestId())
                        && entry.getValue().completion().pendingResult()) return true;
            }
            return false;
        }
    }

    // All input ownership changes are serialized with admission on turns.
    static final class Capture {
        final TurnRef ref;
        final Owner owner;
        final AsrTurnTrace trace;
        final boolean anonymous;
        final ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        OnlineSpeechStream stream;
        boolean sealed;

        Capture(TurnRef ref, Owner owner, AsrTurnTrace trace, boolean anonymous) {
            this.ref = ref;
            this.owner = owner;
            this.trace = trace;
            this.anonymous = anonymous;
        }
    }

    Capture capture;
    record AnonymousSnapshot(TurnRef ref, RequestLocation location) {}
    AnonymousSnapshot anonymous;
    volatile SessionContext ctx;
    String deviceId;
    volatile String segmentId;
    final RealtimeChatBridge realtimeChat;
    long segmentSeq;

    private final OnlineSpeechProvider online;
    private final BusinessDialogue businessDialogue;

    GatewayConnection(WebSocketSession session, GatewayDownlink downlink, OnlineSpeechProvider online,
                      BusinessDialogue businessDialogue, TurnRecognizer nlu, TelemetryRecorder recorder,
                      ScheduledExecutorService scheduler, long safetyTimeoutMs, long nluGraceMs,
                      RealtimeChatProvider standalone) {
        this.safetyTimeoutMs = safetyTimeoutMs;
        turns = new TurnAdmission<>(epoch, System::nanoTime, downlink.drain);
        this.session = session;
        this.online = online;
        this.businessDialogue = businessDialogue;
        realtimeChat = new RealtimeChatBridge(this, downlink, online, standalone, scheduler);
        // Late arbiter callbacks retain their own permit and decision queue, never the next
        // segment's, even when a retry reuses the same business utterance.
        processing = work -> {
            var scoped = scopeRecorder(recorder);
            var ref = work.ref();
            var permit = work.outputPermit();
            var deadline = work.deadline();
            var connection = new java.lang.ref.WeakReference<>(this);
            var completion = new java.lang.ref.WeakReference<>(work.completion());
            var delivery = new java.lang.ref.WeakReference<>(downlink);
            Queue<DecisionEntry> decisions = new ConcurrentLinkedQueue<>();
            DecisionSink sink = entry -> {
                var current = connection.get();
                if (current != null && permit.allowsOutput() && current.turns.snapshot().processing() == ref) decisions.add(entry);
            };
            var arbiter = new RaceArbiter(safetyTimeoutMs, nluGraceMs, deadline.bound(scheduler), sink,
                    (uid, event) -> {
                        SegmentPipeline.recordArbiterEvent(scoped, uid, event);
                        var current = connection.get();
                        if (event.kind() != CloudArbiterEvent.Kind.PENDING) return;
                        var target = completion.get();
                        var output = delivery.get();
                        if (output != null && current != null && target != null
                                && !current.closed && deadline.remainingNanos() > 0
                                && current.turns.snapshot().processing() == ref && permit.allowsOutput()) {
                            output.guarded(current.writer, ref, target::contentAllowed)
                                    .sendPending(current.session, event.segmentId());
                        }
                    });
            return new Processing(arbiter, new SegmentPipeline(online, arbiter, nlu, sink, scoped), decisions);
        };
    }

    /** Both transport teardown and bean destruction own the same upstream resources. */
    void close() {
        closed = true;
        independent.values().forEach(GatewayOperation::close);
        TurnAdmission.Transition<GatewayTurnCoordinator.Pending> change;
        OnlineSpeechStream stream;
        synchronized (turns) {
            change = turns.close();
            stream = capture == null ? null : capture.stream;
            capture = null;
            anonymous = null;
        }
        if (lease != null) {
            // A provider cancellation or conversation cleanup may block independently of the others.
            Thread.startVirtualThread(() -> cleanup(realtimeChat::close));
            Thread.startVirtualThread(() -> cancelStream(stream));
        }
        change.wake();
        revoke(change);
        taskContexts.clear();
        if (dialogueNegotiated) {
            synchronized (scopeLock) {
                SessionContext bound = conversationScoped ? activeConversation : ctx;
                if (bound != null) cleanup(() -> businessDialogue.disconnect(bound));
                activeConversation = null;
            }
        }
        owners.values().forEach(owner -> {
            owner.completion().stopTimer();
            owner.release().getAsBoolean();
        });
        owners.clear();
        news.values().forEach(endpoint -> cleanup(endpoint::stop));
        news.clear();
        travelReady.clear();
        try {
            if (lease == null) cancelStream(stream);
            for (var slot : change.released()) {
                if (slot.work() != null) slot.work().cancelUnstarted();
            }
        } finally {
            if (lease == null) cleanup(realtimeChat::close);
            connExecutor.shutdownNow();
        }
    }

    private static void cleanup(Runnable action) {
        try { action.run(); }
        catch (RuntimeException ignored) { /* Release independent resources even on provider failure. */ }
    }

    static void cancelStream(OnlineSpeechStream stream) {
        try { if (stream != null) stream.cancel(); }
        catch (RuntimeException ignored) { /* Continue releasing other owners. */ }
    }
}
