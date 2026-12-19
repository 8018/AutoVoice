package com.autovoice.server.gateway;

import com.autovoice.server.arbitration.DecisionSink;
import com.autovoice.server.arbitration.RaceArbiter;
import com.autovoice.server.contracts.BusinessDialogue;
import com.autovoice.server.contracts.CloudArbiterEvent;
import com.autovoice.server.contracts.DecisionEntry;
import com.autovoice.server.contracts.OnlineSpeechProvider;
import com.autovoice.server.contracts.OnlineSpeechStream;
import com.autovoice.server.contracts.RealtimeChatProvider;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.nlu.NluService;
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
    volatile boolean dialogueNegotiated;
    GatewayNavigationGuards.Negotiated navigation;
    boolean dialogueHandshakeDone;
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
    volatile long helloDeadlineAtMs;
    /** D10b:本连接下行预算(慢客户端保护)。 */
    final DownlinkBudget downlinkBudget;

    /** 本连接串行工作线程（M2 / JDK 21 虚拟线程）：audio_end 后的段处理按连接 FIFO 串行执行，不占 OS 线程与 WS 消息线程。 */
    final ExecutorService connExecutor = Executors.newSingleThreadExecutor(
            Thread.ofVirtual().name("gateway-conn-", CONN_SEQ.incrementAndGet()).factory());
    final AtomicReference<String> routePreviewPending = new AtomicReference<>();
    final Queue<DecisionEntry> pendingDecisions = new ConcurrentLinkedQueue<>();
    final ConcurrentMap<String, TurnOutputPermit> outputPermits = new ConcurrentHashMap<>();
    final AtomicLong nextTurnOrder = new AtomicLong();
    final ConcurrentMap<String, Long> turnOrder = new ConcurrentHashMap<>();
    boolean newsEnabled;
    final ConcurrentMap<String, NewsStreamEndpoint> news = new ConcurrentHashMap<>();
    final ConcurrentMap<String, String> travelReady = new ConcurrentHashMap<>();
    final DecisionSink sink = entry -> {
        TurnOutputPermit permit = outputPermits.get(entry.utteranceId());
        if (permit == null || permit.allowsOutput()) pendingDecisions.add(entry);
    };
    final RaceArbiter arbiter;
    final SegmentPipeline pipeline;
    final ByteArrayOutputStream pcm = new ByteArrayOutputStream();
    SessionContext ctx;
    SessionContext audioContext; // Frozen at audio_start; concurrent text requests have their own context.
    String deviceId; // 鉴权通过后记录（日志/审计用；authEnabled=false 时恒 null）
    String utteranceId; // 端侧 utteranceId 或自增回退（u-N），决策事件/链路插桩复用
    String segmentId; // 当前话语的客户端生成 ID（audio_start 可选字段，reply/error 回显）
    volatile TurnOutputPermit activePermit;
    volatile AsrTurnTrace activeAsrTrace;
    final ConnectionTurnCoordinator<GatewayTurnCoordinator.SegmentWork> turns = new ConnectionTurnCoordinator<>();
    final RealtimeChatBridge realtimeChat;
    boolean audioActive;
    volatile OnlineSpeechStream onlineStream;
    long segmentSeq;

    private final OnlineSpeechProvider online;
    private final BusinessDialogue businessDialogue;

    GatewayConnection(WebSocketSession session, GatewayDownlink downlink, OnlineSpeechProvider online,
                      BusinessDialogue businessDialogue, NluService nlu, TelemetryRecorder recorder,
                      ScheduledExecutorService scheduler, long safetyTimeoutMs, long nluGraceMs,
                      long downlinkBudgetBytes) {
        this.session = session;
        this.online = online;
        this.businessDialogue = businessDialogue;
        this.downlinkBudget = new DownlinkBudget(downlinkBudgetBytes);
        RealtimeChatProvider chatProvider = online instanceof RealtimeChatProvider provider
                ? provider : null;
        realtimeChat = new RealtimeChatBridge(session, chatProvider, connExecutor, downlink,
                () -> ctx, () -> segmentId);
        // B3：仲裁过程事件（received/won/lost）经 eventSink 映射为 telemetry 插桩；
        // 迟到事件在 decide() 返回后仍可能触发（宽限期任务），utteranceId 随事件绑定正确轮次。
        // B5：PENDING 事件 → 额外下发 pending 占位消息（segmentId 用事件携带的快照，
        // 不可读本类可变字段——回调可能已被下一轮 audio_start 覆盖）。
        // 构造器内初始化：lambda 引用 final session，字段初始化器阶段它尚未赋值。
        arbiter = new RaceArbiter(safetyTimeoutMs, nluGraceMs, scheduler, sink,
                (uid, event) -> {
                    SegmentPipeline.recordArbiterEvent(recorder, uid, event);
                    TurnOutputPermit permit = outputPermits.get(uid);
                    if (event.kind() == CloudArbiterEvent.Kind.PENDING
                            && (permit == null || permit.allowsOutput())) {
                        downlink.sendPending(session, event.segmentId());
                    }
                });
        pipeline = new SegmentPipeline(online, arbiter, nlu, sink, recorder);
    }

    /** Both transport teardown and bean destruction own the same upstream resources. */
    void close() {
        taskContexts.clear();
        if (dialogueNegotiated) {
            synchronized (scopeLock) {
                SessionContext bound = conversationScoped ? activeConversation : ctx;
                if (bound != null) businessDialogue.disconnect(bound);
                activeConversation = null;
            }
        }
        outputPermits.values().forEach(
                permit -> {
                    permit.revoke(TurnOutputPermit.RevocationReason.CONNECTION_CLOSED);
                    online.cancel(ctx, permit.utteranceId());
                });
        news.values().forEach(NewsStreamEndpoint::stop);
        news.clear();
        travelReady.clear();
        OnlineSpeechStream stream = onlineStream;
        onlineStream = null;
        try {
            if (stream != null) stream.cancel();
            GatewayTurnCoordinator.SegmentWork processing = turns.processing();
            GatewayTurnCoordinator.SegmentWork queued = turns.queued();
            if (processing != null && processing.inputStream() != null) processing.inputStream().cancel();
            if (queued != null && queued.inputStream() != null) queued.inputStream().cancel();
            turns.clear();
        } catch (RuntimeException ignored) {
            // A failed upstream cancellation must not skip the other resource owners.
        } finally {
            realtimeChat.close();
            connExecutor.shutdownNow();
        }
    }
}
