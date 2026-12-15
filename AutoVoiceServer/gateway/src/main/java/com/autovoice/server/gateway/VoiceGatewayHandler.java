package com.autovoice.server.gateway;

import com.autovoice.server.arbitration.DecisionSink;
import com.autovoice.server.arbitration.RaceArbiter;
import com.autovoice.server.contracts.NavigationRoutePreview;
import com.autovoice.server.contracts.NavigationTurns;
import com.autovoice.protocol.navigation.NavigationWire;
import com.autovoice.server.contracts.CloudArbiterEvent;
import com.autovoice.server.contracts.DecisionEntry;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.OnlineSpeechProvider;
import com.autovoice.server.contracts.OnlineTextProvider;
import com.autovoice.server.contracts.OnlineSpeechResult;
import com.autovoice.server.contracts.OnlineAudioSink;
import com.autovoice.server.contracts.OnlineAsrSink;
import com.autovoice.server.contracts.OnlineSpeechStream;
import com.autovoice.server.contracts.Reply;
import com.autovoice.server.contracts.RealtimeChatProvider;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.TtsProvider;
import com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 网关 WebSocket 处理器（shared/protocol.md §5 时序）：
 *
 * <ul>
 *   <li>{@code hello} → 校验通过后回 {@code ready}（sessionId 由 SessionRegistry 取或新建）；</li>
 *   <li>{@code audio_start} → 记录 utteranceId（优先采纳端侧值，缺失回退自增 {@code u-N}）并开始累积 PCM；</li>
 *   <li>二进制帧 → 累积 PCM（S16LE/16kHz/单声道，协议不校验内容）；</li>
 *   <li>{@code audio_end} → 异步（本连接串行工作线程，M2 多设备加固）：快照本段上下文后立即
 *       返回，流水线处理不占 WS 消息线程——{@code decision} 事件与最终 {@code reply} 由工作线程
 *       随后下发（协议 §5 时序不变）；每连接保留一个处理轮和一个候选轮；</li>
 *   <li>{@code tts_request} → 独立 TTS 链路（不依赖本轮的识别/仲裁）：合成文本 →
 *       下发 {@code tts_response}；失败 → error（code TTS_FAILED）。</li>
 * </ul>
 *
 * <p>下行收敛（TTS 解耦，协议 v1.1）：reply 只携带语义——有 intent 时 kind=action
 * （intent + speakText），纯文本时 kind=text（text 与 speakText 同带）；<b>不再下发音频</b>，
 * 播报由端侧按回复文本另发 tts_request 获取。</p>
 *
 * <p>每连接一个 {@link SegmentPipeline} 实例（含各自注入同一连接 {@link DecisionSink} 的
 * RaceArbiter）；demo 单线程同步处理段，吞吐不是目标。非法消息 → 下发 error（hello 类错误码 BAD_HELLO，
 * 其余 INTERNAL），不关闭连接。</p>
 */
public final class VoiceGatewayHandler implements WebSocketHandler, AutoCloseable {

    public static final String PROTOCOL_VERSION = "1.1";
    private static final String TRIP_DRAFT_PROTOCOL_VERSION = "1.2";
    private static final String BUSINESS_OPERATION = "business_operation_v1";
    private static final String CONVERSATION_SCOPE = "conversation_scope_v1";
    private static final String TRIP_DRAFT_CAPABILITY = "navigationTripDraft";
    public static final String DEFAULT_LANGUAGE = "zh-CN";
    static final long DEFAULT_SAFETY_TIMEOUT_MS = 4000;
    static final long DEFAULT_ASR_FAIL_WAIT_MS = 2000;
    static final long DEFAULT_NLU_GRACE_MS = 450;
    static final int DEFAULT_MAX_CONNECTIONS = 32;
    /** 单段最多 60 秒 PCM（16kHz / 16bit / mono），防止连接持续推帧耗尽堆内存。 */
    static final int DEFAULT_MAX_AUDIO_BYTES = 60 * 16_000 * 2;
    /** D10a:每设备并发连接上限(未认证连接按空主体独立计数)。 */
    static final int DEFAULT_PER_DEVICE_CONNECTIONS = 4;
    /** D10a:重建连接后完成握手的期限;超时关闭,避免只占名额不握手。 */
    static final long DEFAULT_HELLO_DEADLINE_MS = 10_000;
    /** D12a:排空期限——停止接入后等待在途工作的上限(超时按期限结束)。 */
    static final long DEFAULT_DRAIN_TIMEOUT_MS = 30_000;
    /** D10b:每连接下行字节预算(未完成发送的累计上限),防慢客户端无界堆积。 */
    static final long DEFAULT_DOWNLINK_BUDGET_BYTES = 4L * 1024 * 1024;
    private static final long TURN_CACHE_TTL_MS = TimeUnit.MINUTES.toMillis(2);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Logger LOG = LoggerFactory.getLogger(VoiceGatewayHandler.class);

    private final OnlineSpeechProvider online;
    private final GatewayTextEndpoint textEndpoint;
    private final com.autovoice.server.contracts.BusinessDialogue businessDialogue;
    private final GatewayDialogueEndpoint dialogueEndpoint;
    private final GatewayTtsEndpoint ttsEndpoint;
    private final NluService nlu;
    private final SessionRegistry registry;
    /** D05a:输出准入后的导航候选提交点(默认 NONE,测试与旧装配不感知)。 */
    private final com.autovoice.server.contracts.NavigationDialog navigationDialog;
    private NavigationTurns navigationTurns;
    private final long safetyTimeoutMs;
    private final long nluGraceMs;
    private final GatewayDownlink downlink;
    private final GatewayRoutePreviewEndpoint routePreviewEndpoint;

    /** 接入网关（M1）：authEnabled=false → 裸连兼容（本地）；否则 hello 须携带合法 deviceId+authToken。 */
    private final boolean authEnabled;
    /** 合法设备表 {@code {deviceId: token}}（值不打印，仅 MessageDigest.isEqual 比对）。 */
    private final Map<String, String> authDevices;
    /** 并发连接上限（含所有设备），超限新连接直接 close(4001) 不登记。 */
    private final int maxConnections;
    /** D10a 每设备并发连接配额(未认证连接按空主体单独计数)。 */
    private final com.autovoice.server.contracts.ConnectionQuota connectionQuota;
    /** D10a hello 截止:连接建立后该期限内未完成握手即关闭(防止只占名额不握手)。 */
    private final long helloDeadlineMs;
    /** D12a 排空闸门:排空期间拒绝新连接;在途工作计数用于排空判定。 */
    private volatile boolean draining;
    private final java.util.concurrent.atomic.AtomicInteger inFlightTurns = new java.util.concurrent.atomic.AtomicInteger();
    private volatile long drainStartedAtMs;
    private final long drainTimeoutMs;
    /** D10b:每连接下行字节预算(可配置,便于测试与按容量调优)。 */
    private final long downlinkBudgetBytes;
    /** 单段 PCM 累积上限。 */
    private final int maxAudioBytes;
    /** 原子连接配额；size()+put 不是原子操作，不能作为并发接入守卫。 */
    private final AtomicInteger activeConnections = new AtomicInteger();

    /** 各连接共用的仲裁计时线程池（daemon，demo 规模足够）。 */
    private boolean allowNews;
    private static final String NEWS = com.autovoice.server.contracts.NewsSlot.KEY;
    private final ExecutorService newsWorkers = new java.util.concurrent.ThreadPoolExecutor(
            0, 8, 30, TimeUnit.SECONDS, new java.util.concurrent.SynchronousQueue<>());

    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "gateway-arbiter");
        t.setDaemon(true);
        return t;
    });

    /** 链路事件记录器（Task 4 插桩，注入各连接 SegmentPipeline；telemetry 禁用时是 Noop）。 */
    private final TelemetryRecorder recorder;

    /** 每连接串行工作线程命名序号（M2：audio_end 异步化）。 */
    private static final AtomicInteger CONN_SEQ = new AtomicInteger();

    /** 每连接状态：pipeline / 会话 / 累积 PCM / 待下发决策事件。 */
    private final ConcurrentMap<WebSocketSession, ConnectionState> connections = new ConcurrentHashMap<>();

    /** Short-lived duplicate marker. Duplicate turns are rejected; business replies are never replayed. */
    private final ConcurrentMap<TurnKey, Long> completedTurns = new ConcurrentHashMap<>();
    /** Accepted explicit text IDs are never replayed, including after reconnect. */
    private final ConcurrentMap<TurnKey, Long> acceptedTextRequests = new ConcurrentHashMap<>();

    /** 推荐主构造器：通过 {@link GatewayOptions} Builder 注入参数，替代 19 参层叠构造器。 */
    public VoiceGatewayHandler(OnlineSpeechProvider online, TtsProvider tts,
                               NluService nlu, SessionRegistry registry,
                               GatewayOptions options) {
        this(online, tts, nlu, registry,
                options.safetyTimeoutMs(), options.asrFailWaitMs(), options.nluGraceMs(),
                options.authEnabled(), options.authDevices(), options.maxConnections(),
                options.maxAudioBytes(), options.recorder(), options.navigationDialog(),
                options.connectionQuota(), options.helloDeadlineMs(), options.drainTimeoutMs(),
                options.downlinkBudgetBytes(), options.routePreview(), options.businessDialogue());
        this.allowNews = options.newsEnabled();
        this.navigationTurns = options.navigationTurns();
    }

    /** demo 默认仲裁参数（安全兜底 4s，NLU 宽限期 450ms）；鉴权关、连接上限 32。 */
    public VoiceGatewayHandler(OnlineSpeechProvider online, TtsProvider tts,
                               NluService nlu, SessionRegistry registry) {
        this(online, tts, nlu, registry, DEFAULT_SAFETY_TIMEOUT_MS, DEFAULT_ASR_FAIL_WAIT_MS,
                DEFAULT_NLU_GRACE_MS);
    }

    public VoiceGatewayHandler(OnlineSpeechProvider online, TtsProvider tts,
                               NluService nlu, SessionRegistry registry,
                               long safetyTimeoutMs, long asrFailWaitMs) {
        this(online, tts, nlu, registry, safetyTimeoutMs, asrFailWaitMs, DEFAULT_NLU_GRACE_MS);
    }

    public VoiceGatewayHandler(OnlineSpeechProvider online, TtsProvider tts,
                               NluService nlu, SessionRegistry registry,
                               long safetyTimeoutMs, long asrFailWaitMs, long nluGraceMs) {
        this(online, tts, nlu, registry, safetyTimeoutMs, asrFailWaitMs, nluGraceMs,
                false, Map.of(), DEFAULT_MAX_CONNECTIONS, DEFAULT_MAX_AUDIO_BYTES,
                NoopTelemetryRecorder.INSTANCE);
    }

    /**
     * 完整构造：接入策略（鉴权开关/设备表/连接上限）由 AppConfig 从 {@code autovoice.gateway.*}
     * 注入；recorder 为链路事件记录器（Task 4，AppConfig 注入 TelemetryService/Noop）。
     */
    public VoiceGatewayHandler(OnlineSpeechProvider online, TtsProvider tts,
                               NluService nlu, SessionRegistry registry,
                               long safetyTimeoutMs, long asrFailWaitMs, long nluGraceMs,
                               boolean authEnabled, Map<String, String> authDevices, int maxConnections,
                               TelemetryRecorder recorder) {
        this(online, tts, nlu, registry, safetyTimeoutMs, asrFailWaitMs, nluGraceMs,
                authEnabled, authDevices, maxConnections, DEFAULT_MAX_AUDIO_BYTES, recorder);
    }

    public VoiceGatewayHandler(OnlineSpeechProvider online, TtsProvider tts,
                               NluService nlu, SessionRegistry registry,
                               long safetyTimeoutMs, long asrFailWaitMs, long nluGraceMs,
                               boolean authEnabled, Map<String, String> authDevices, int maxConnections,
                               int maxAudioBytes, TelemetryRecorder recorder) {
        this(online, tts, nlu, registry, safetyTimeoutMs, asrFailWaitMs, nluGraceMs,
                authEnabled, authDevices, maxConnections, maxAudioBytes, recorder,
                com.autovoice.server.contracts.NavigationDialog.NONE);
    }

    public VoiceGatewayHandler(OnlineSpeechProvider online, TtsProvider tts,
                               NluService nlu, SessionRegistry registry,
                               long safetyTimeoutMs, long asrFailWaitMs, long nluGraceMs,
                               boolean authEnabled, Map<String, String> authDevices, int maxConnections,
                               int maxAudioBytes, TelemetryRecorder recorder,
                               com.autovoice.server.contracts.NavigationDialog navigationDialog) {
        this(online, tts, nlu, registry, safetyTimeoutMs, asrFailWaitMs, nluGraceMs,
                authEnabled, authDevices, maxConnections, maxAudioBytes, recorder,
                navigationDialog,
                new com.autovoice.server.contracts.ConnectionQuota(DEFAULT_PER_DEVICE_CONNECTIONS),
                DEFAULT_HELLO_DEADLINE_MS, DEFAULT_DRAIN_TIMEOUT_MS);
    }

    public VoiceGatewayHandler(OnlineSpeechProvider online, TtsProvider tts,
                               NluService nlu, SessionRegistry registry,
                               long safetyTimeoutMs, long asrFailWaitMs, long nluGraceMs,
                               boolean authEnabled, Map<String, String> authDevices, int maxConnections,
                               int maxAudioBytes, TelemetryRecorder recorder,
                               com.autovoice.server.contracts.NavigationDialog navigationDialog,
                               com.autovoice.server.contracts.ConnectionQuota connectionQuota,
                               long helloDeadlineMs, long drainTimeoutMs) {
        this(online, tts, nlu, registry, safetyTimeoutMs, asrFailWaitMs, nluGraceMs,
                authEnabled, authDevices, maxConnections, maxAudioBytes, recorder,
                navigationDialog, connectionQuota, helloDeadlineMs, drainTimeoutMs,
                DEFAULT_DOWNLINK_BUDGET_BYTES);
    }

    public VoiceGatewayHandler(OnlineSpeechProvider online, TtsProvider tts,
                               NluService nlu, SessionRegistry registry,
                               long safetyTimeoutMs, long asrFailWaitMs, long nluGraceMs,
                               boolean authEnabled, Map<String, String> authDevices, int maxConnections,
                               int maxAudioBytes, TelemetryRecorder recorder,
                               com.autovoice.server.contracts.NavigationDialog navigationDialog,
                               com.autovoice.server.contracts.ConnectionQuota connectionQuota,
                               long helloDeadlineMs, long drainTimeoutMs,
                               long downlinkBudgetBytes) {
        this(online, tts, nlu, registry, safetyTimeoutMs, asrFailWaitMs, nluGraceMs,
                authEnabled, authDevices, maxConnections, maxAudioBytes, recorder,
                navigationDialog, connectionQuota, helloDeadlineMs, drainTimeoutMs,
                downlinkBudgetBytes, NavigationRoutePreview.NONE);
    }

    public VoiceGatewayHandler(OnlineSpeechProvider online, TtsProvider tts,
                               NluService nlu, SessionRegistry registry,
                               long safetyTimeoutMs, long asrFailWaitMs, long nluGraceMs,
                               boolean authEnabled, Map<String, String> authDevices, int maxConnections,
                               int maxAudioBytes, TelemetryRecorder recorder,
                               com.autovoice.server.contracts.NavigationDialog navigationDialog,
                               com.autovoice.server.contracts.ConnectionQuota connectionQuota,
                               long helloDeadlineMs, long drainTimeoutMs,
                               NavigationRoutePreview routePreview) {
        this(online, tts, nlu, registry, safetyTimeoutMs, asrFailWaitMs, nluGraceMs,
                authEnabled, authDevices, maxConnections, maxAudioBytes, recorder,
                navigationDialog, connectionQuota, helloDeadlineMs, drainTimeoutMs,
                DEFAULT_DOWNLINK_BUDGET_BYTES, routePreview);
    }

    private VoiceGatewayHandler(OnlineSpeechProvider online, TtsProvider tts,
                               NluService nlu, SessionRegistry registry,
                               long safetyTimeoutMs, long asrFailWaitMs, long nluGraceMs,
                               boolean authEnabled, Map<String, String> authDevices, int maxConnections,
                               int maxAudioBytes, TelemetryRecorder recorder,
                               com.autovoice.server.contracts.NavigationDialog navigationDialog,
                               com.autovoice.server.contracts.ConnectionQuota connectionQuota,
                               long helloDeadlineMs, long drainTimeoutMs,
                               long downlinkBudgetBytes, NavigationRoutePreview routePreview) {
        this(online, tts, nlu, registry, safetyTimeoutMs, asrFailWaitMs, nluGraceMs,
                authEnabled, authDevices, maxConnections, maxAudioBytes, recorder, navigationDialog,
                connectionQuota, helloDeadlineMs, drainTimeoutMs, downlinkBudgetBytes, routePreview,
                com.autovoice.server.contracts.BusinessDialogue.NONE);
    }

    public VoiceGatewayHandler(OnlineSpeechProvider online, TtsProvider tts,
                               NluService nlu, SessionRegistry registry,
                               long safetyTimeoutMs, long asrFailWaitMs, long nluGraceMs,
                               boolean authEnabled, Map<String, String> authDevices, int maxConnections,
                               int maxAudioBytes, TelemetryRecorder recorder,
                               com.autovoice.server.contracts.NavigationDialog navigationDialog,
                               com.autovoice.server.contracts.ConnectionQuota connectionQuota,
                               long helloDeadlineMs, long drainTimeoutMs, NavigationRoutePreview routePreview,
                               com.autovoice.server.contracts.BusinessDialogue businessDialogue) {
        this(online, tts, nlu, registry, safetyTimeoutMs, asrFailWaitMs, nluGraceMs,
                authEnabled, authDevices, maxConnections, maxAudioBytes, recorder, navigationDialog,
                connectionQuota, helloDeadlineMs, drainTimeoutMs, DEFAULT_DOWNLINK_BUDGET_BYTES,
                routePreview, businessDialogue);
    }

    private VoiceGatewayHandler(OnlineSpeechProvider online, TtsProvider tts,
                               NluService nlu, SessionRegistry registry,
                               long safetyTimeoutMs, long asrFailWaitMs, long nluGraceMs,
                               boolean authEnabled, Map<String, String> authDevices, int maxConnections,
                               int maxAudioBytes, TelemetryRecorder recorder,
                               com.autovoice.server.contracts.NavigationDialog navigationDialog,
                               com.autovoice.server.contracts.ConnectionQuota connectionQuota,
                               long helloDeadlineMs, long drainTimeoutMs, long downlinkBudgetBytes,
                               NavigationRoutePreview routePreview,
                               com.autovoice.server.contracts.BusinessDialogue businessDialogue) {
        this.businessDialogue = businessDialogue == null ? com.autovoice.server.contracts.BusinessDialogue.NONE : businessDialogue;
        this.downlinkBudgetBytes = downlinkBudgetBytes < 1
                ? DEFAULT_DOWNLINK_BUDGET_BYTES : downlinkBudgetBytes;
        this.downlink = new GatewayDownlink((int) Math.min(Integer.MAX_VALUE,
                this.downlinkBudgetBytes), session -> {
                    ConnectionState state = connections.get(session);
                    return state != null && !state.closed && state.dialogueNegotiated;
                }, session -> {
                    ConnectionState state = connections.get(session);
                    return state != null && state.operationCommands;
                });
        this.dialogueEndpoint = new GatewayDialogueEndpoint(this.businessDialogue, downlink, scheduler);
        this.drainTimeoutMs = drainTimeoutMs < 1 ? DEFAULT_DRAIN_TIMEOUT_MS : drainTimeoutMs;
        this.connectionQuota = connectionQuota == null
                ? new com.autovoice.server.contracts.ConnectionQuota(DEFAULT_PER_DEVICE_CONNECTIONS)
                : connectionQuota;
        this.helloDeadlineMs = helloDeadlineMs < 1 ? DEFAULT_HELLO_DEADLINE_MS : helloDeadlineMs;
        this.online = online;
        this.textEndpoint = new GatewayTextEndpoint(online instanceof OnlineTextProvider provider ? provider : null);
        this.ttsEndpoint = new GatewayTtsEndpoint(tts, downlink);
        this.routePreviewEndpoint = new GatewayRoutePreviewEndpoint(routePreview, downlink);
        this.nlu = nlu;
        this.registry = registry;
        this.safetyTimeoutMs = safetyTimeoutMs;
        this.nluGraceMs = nluGraceMs;
        this.authEnabled = authEnabled;
        this.authDevices = authDevices;
        this.maxConnections = maxConnections;
        this.maxAudioBytes = maxAudioBytes < 1 ? DEFAULT_MAX_AUDIO_BYTES : maxAudioBytes;
        this.recorder = recorder;
        this.navigationDialog = navigationDialog == null
                ? com.autovoice.server.contracts.NavigationDialog.NONE : navigationDialog;
    }

    /** D05a:获准输出的候选回复在准入后提交(晚到/落败回复到不了这里)。 */
    private static boolean requiresTripDraft(Intent intent) {
        return GatewayNavigationGuards.requiresTripDraft(intent);
    }

    private static boolean requiresRoutePreview(Intent intent) {
        return GatewayNavigationGuards.requiresRoutePreview(intent);
    }

    private static boolean supportsRoutePreview(SessionContext context) {
        return GatewayNavigationGuards.supportsRoutePreview(context);
    }

    private boolean commitNavigationOnAdmit(SessionContext ctx, SegmentPipeline.SegmentResult result) {
        return GatewayNavigationGuards.commitOnAdmit(ctx, result, businessDialogue, navigationDialog);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        if (draining) {
            // D12a:排空期间不再接入新连接(负载均衡应已按 /health/ready 摘除本实例)
            LOG.info("connection rejected while draining: {}", session.getId());
            downlink.closePolicy(session, "server draining");
            return;
        }
        int admitted = activeConnections.incrementAndGet();
        if (admitted > maxConnections) {
            activeConnections.decrementAndGet();
            LOG.warn("connection limit reached ({}), rejecting {}", maxConnections, session.getId());
            downlink.closePolicy(session, "connection limit reached");
            return;
        }
        // D10a:未认证连接的配额按空主体计;握手认证后迁移到设备主体(见 onHello)
        if (!connectionQuota.tryAcquire("")) {
            activeConnections.decrementAndGet();
            LOG.warn("per-subject connection quota reached, rejecting {}", session.getId());
            downlink.closePolicy(session, "connection quota reached");
            return;
        }
        ConnectionState state = new ConnectionState(session);
        state.quotaSubject = "";
        state.helloDeadlineAtMs = System.currentTimeMillis() + helloDeadlineMs;
        ConnectionState previous = connections.putIfAbsent(session, state);
        if (previous != null) {
            activeConnections.decrementAndGet();
            connectionQuota.release("");
            return;
        }
        // hello 截止:期限内未完成握手 → 关闭,避免只占接入名额
        scheduler.schedule(() -> enforceHelloDeadline(session), helloDeadlineMs, TimeUnit.MILLISECONDS);
    }

    /** D12a:进入排空——停止接入新连接,等待在途轮次结束(有期限)。 */
    public void beginDraining() {
        draining = true;
        drainStartedAtMs = System.currentTimeMillis();
        LOG.info("gateway draining: {} in-flight turns", inFlightTurns.get());
    }

    /** D12a:排空是否完成(无在途,或超过排空期限)。 */
    public boolean drainComplete() {
        if (!draining) {
            return false;
        }
        if (inFlightTurns.get() == 0) {
            return true;
        }
        return System.currentTimeMillis() - drainStartedAtMs >= drainTimeoutMs;
    }

    /** D10a:握手截止检查(幂等:已握手/已关闭时 no-op);包私有便于确定性测试。 */
    void enforceHelloDeadline(WebSocketSession session) {
        ConnectionState st = connections.get(session);
        if (st == null) return;
        if (st.ctx != null) return; // 已握手
        if (System.currentTimeMillis() < st.helloDeadlineAtMs) return; // 期限被延长(不应发生,防御)
        LOG.info("hello deadline exceeded, closing {}", session.getId());
        downlink.closePolicy(session, "hello deadline exceeded");
        removeConnection(session);
    }

    @Override
    public void handleMessage(WebSocketSession session, WebSocketMessage<?> message) {
        ConnectionState st = connections.get(session);
        if (st == null) {
            downlink.closePolicy(session, "connection not admitted");
            return;
        }
        if (message instanceof BinaryMessage bm) {
            ByteBuffer buf = bm.getPayload();
            byte[] bytes = new byte[buf.remaining()];
            buf.get(bytes);
            if (st.realtimeChat.appendIfActive(bytes)) return;
            if (st.audioActive) {
                if ((long) st.pcm.size() + bytes.length > maxAudioBytes) {
                    st.audioActive = false;
                    st.pcm.reset();
                    downlink.sendError(session, st.ctx, "AUDIO_TOO_LARGE",
                            "audio segment exceeds " + maxAudioBytes + " bytes", st.segmentId);
                    return;
                }
                st.pcm.writeBytes(bytes);
                OnlineSpeechStream stream = st.onlineStream;
                if (stream != null) {
                    try { stream.append(bytes); }
                    catch (RuntimeException error) {
                        stream.cancel();
                        st.onlineStream = null;
                        LOG.warn("streaming ASR append failed; batch fallback on audio_end", error);
                    }
                }
            }
            return;
        }
        if (!(message instanceof TextMessage tm)) {
            return;
        }
        Map<String, Object> msg;
        try {
            msg = GatewayCodec.decode(tm.getPayload());
        } catch (IllegalArgumentException e) {
            downlink.sendError(session, st.ctx, errorCodeOf(tm.getPayload()),
                    "invalid message: " + e.getMessage(), st.segmentId);
            return;
        }
        String type = (String)msg.get("type");
        var bodyFields = castPayload(msg);
        String rejected = GatewayNavigationGuards.reject(st.navigation,type,bodyFields);
        if (rejected != null) {
            String segment = stringValue(bodyFields.get("segmentId"));
            if ("text_request".equals(type))
                downlink.sendTextError(session,st.ctx,rejected,"input context rejected",segment,stringValue(bodyFields.get("requestId")));
            else downlink.sendError(session,st.ctx,rejected,"input context rejected",segment);
            return;
        }
        switch (type) {
            case "navigation_query" -> onNavigationQuery(st, bodyFields);
            case "hello" -> onHello(session, st, castPayload(msg));
            case "dialogue_event" -> onDialogueEvent(st, castPayload(msg));
            case "audio_start" -> onAudioStart(st, castPayload(msg));
            case "audio_end" -> onAudioEnd(session, st);
            case "text_request" -> onTextRequest(session, st, castPayload(msg));
            case "turn_commit" -> onTurnCommit(st, castPayload(msg));
            case "news_start" -> {
                var body = castPayload(msg);
                String id = stringValue(body.get("utteranceId"));
                if (id != null) {
                    var news = st.news.get(id);
                    if (news != null && news.start(id, stringValue(body.get("segmentId")), newsWorkers))
                        st.news.remove(id, news);
                }
            }
            case "travel_start" -> onTravelStart(st, castPayload(msg));
            case "tts_request" -> ttsEndpoint.request(session, st.ctx, st.downlinkBudget, castPayload(msg));
            case "navigation_route_preview" -> routePreviewEndpoint.request(
                    session, st.ctx, st.routePreviewPending, castPayload(msg));
            case "navigation_selection_start" -> onNavigationSelectionStart(st, castPayload(msg));
            case "cancel_turn" -> onCancelTurn(st, castPayload(msg));
            case "chat_start" -> st.realtimeChat.start(stringValue(castPayload(msg).get("chatId")));
            case "chat_finish" -> st.realtimeChat.finish(stringValue(castPayload(msg).get("chatId")));
            default -> {
                // ready/decision/reply/error/bye/tts_response 为服务端消息，客户端不应发送，忽略
            }
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        removeConnection(session);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus closeStatus) {
        removeConnection(session);
    }

    /** 连接拆除：移除状态并关闭本连接串行工作线程（未决任务随线程池中断丢弃）。 */
    private void removeConnection(WebSocketSession session) {
        var removed = new AtomicReference<ConnectionState>();
        // Publish removal only after the accounting is complete. A second teardown that sees
        // no state must not return while this connection still occupies admission capacity.
        // Only bounded bookkeeping runs in the map transition; upstream effects stay outside.
        connections.computeIfPresent(session, (key, st) -> {
            // Teardown bookkeeping must never wait for stage or downstream I/O.
            // The service serializes stage/disconnect; every output also rechecks this flag.
            st.closed = true;
            activeConnections.decrementAndGet();
            connectionQuota.release(st.quotaSubject == null ? "" : st.quotaSubject);
            removed.set(st);
            return null;
        });
        downlink.release(session);
        if (removed.get() != null) releaseConnection(removed.get());
    }

    /** Both transport teardown and bean destruction own the same upstream resources. */
    private void releaseConnection(ConnectionState st) {
        if (st.dialogueNegotiated) {
            synchronized (st.scopeLock) {
                SessionContext bound = st.conversationScoped ? st.activeConversation : st.ctx;
                if (bound != null) businessDialogue.disconnect(bound);
                st.activeConversation = null;
            }
        }
        st.outputPermits.values().forEach(
                permit -> {
                    permit.revoke(TurnOutputPermit.RevocationReason.CONNECTION_CLOSED);
                    online.cancel(st.ctx, permit.utteranceId());
                });
        st.news.values().forEach(NewsStreamEndpoint::stop);
        st.news.clear();
        st.travelReady.clear();
        OnlineSpeechStream stream = st.onlineStream;
        st.onlineStream = null;
        try {
            if (stream != null) stream.cancel();
            SegmentWork processing = st.turns.processing();
            SegmentWork queued = st.turns.queued();
            if (processing != null && processing.inputStream() != null) processing.inputStream().cancel();
            if (queued != null && queued.inputStream() != null) queued.inputStream().cancel();
            st.turns.clear();
        } catch (RuntimeException ignored) {
            // A failed upstream cancellation must not skip the other resource owners.
        } finally {
            st.realtimeChat.close();
            st.connExecutor.shutdownNow();
        }
    }

    @Override
    public boolean supportsPartialMessages() {
        return false;
    }

    /**
     * hello：接入策略校验（M1，authEnabled 时）→ SessionRegistry 取会话，不存在则新建 →
     * 回 ready（sessionId 以服务端采纳为准）。鉴权失败：error(BAD_AUTH) + close(4001)。
     */
    private void onHello(WebSocketSession session, ConnectionState st, Map<String, Object> payload) {
        if (authEnabled) {
            String deviceId = payload.get("deviceId") != null ? String.valueOf(payload.get("deviceId")) : null;
            String authToken = payload.get("authToken") != null ? String.valueOf(payload.get("authToken")) : null;
            String expected = deviceId == null ? null : authDevices.get(deviceId);
            if (expected == null || authToken == null
                    || !MessageDigest.isEqual(authToken.getBytes(StandardCharsets.UTF_8),
                                              expected.getBytes(StandardCharsets.UTF_8))) {
                LOG.warn("auth failed for deviceId={} session={}", deviceId, session.getId());
                downlink.sendError(session, st.ctx,
                        "BAD_AUTH", "invalid device credentials", st.segmentId);
                downlink.closePolicy(session, "bad auth");
                return;
            }
            // A WebSocket connection has one authenticated principal for its whole lifetime.
            // A second hello may be an idempotent retry, but must never switch the principal
            // while retaining the first principal's SessionContext.
            if (st.deviceId != null && !st.deviceId.equals(deviceId)) {
                LOG.warn("principal switch denied for session {}", session.getId());
                downlink.sendError(session, st.ctx, "PRINCIPAL_SWITCH_DENIED",
                        "authenticated principal cannot change on an existing connection", st.segmentId);
                downlink.closePolicy(session, "principal switch denied");
                return;
            }
            // D10a:按设备主体重新配额(失败即拒绝:同一设备连接数超限)
            if (st.deviceId == null) {
                if (!connectionQuota.tryAcquire(deviceId)) {
                    LOG.warn("per-device connection quota reached, rejecting device {}", deviceId);
                    downlink.sendError(session, st.ctx, "TOO_MANY_CONNECTIONS",
                            "too many connections for this device", st.segmentId);
                    downlink.closePolicy(session, "per-device quota reached");
                    return;
                }
                connectionQuota.release(st.quotaSubject == null ? "" : st.quotaSubject);
                st.quotaSubject = deviceId;
                st.deviceId = deviceId;
            }
            LOG.info("authenticated device {} session {}", deviceId, session.getId());
        }
        String sessionState = "new"; // D15a:new | resumed | reset
        if (st.ctx == null) {
            Object sessionIdRaw = payload.get("sessionId");
            String sessionId = sessionIdRaw == null ? null : String.valueOf(sessionIdRaw);
            if (authEnabled && sessionId != null && !sessionId.isBlank()) {
                // D02a：鉴权开启时按所有者 + 恢复凭据恢复会话,恢复凭据不写日志
                String resumeToken = payload.get("resumeToken") != null
                        ? String.valueOf(payload.get("resumeToken")) : null;
                SessionRegistry.ResumeResult result = registry.resume(sessionId, st.deviceId, resumeToken);
                switch (result) {
                    case OK -> {
                        st.ctx = registry.get(sessionId);
                        sessionState = "resumed";
                    }
                    case NOT_FOUND -> st.ctx = registry.create(DEFAULT_LANGUAGE, st.deviceId);
                    case EXPIRED -> {
                        // D15a:过期会话明确报告 reset(而非直接关闭)——客户端据此清理本地
                        // 状态(会话/候选列表),避免界面继续显示服务端已不认识的列表
                        LOG.warn("session expired for deviceId={}; issuing reset", st.deviceId);
                        st.ctx = registry.create(DEFAULT_LANGUAGE, st.deviceId);
                        sessionState = "reset";
                    }
                    case OWNER_MISMATCH, BAD_CREDENTIAL -> {
                        LOG.warn("session recovery denied for deviceId={}", st.deviceId);
                        downlink.sendError(session, st.ctx, "SESSION_RECOVER_DENIED",
                                "session ownership or recovery credential invalid", st.segmentId);
                        downlink.closePolicy(session, "session recovery denied");
                        return;
                    }
                }
            } else {
                // 兼容路径:鉴权关闭(demo/本地)时按 sessionId 直接恢复,行为与历史一致
                SessionContext ctx = registry.get(sessionId == null ? "" : sessionId);
                if (ctx == null) {
                    ctx = authEnabled
                            ? registry.create(DEFAULT_LANGUAGE, st.deviceId)
                            : registry.create(DEFAULT_LANGUAGE);
                } else if (sessionId != null && !sessionId.isBlank()) {
                    sessionState = "resumed";
                }
                st.ctx = ctx;
            }
        }
        if (st.navigation == null) {
            st.navigation = GatewayNavigationGuards.negotiate(st.ctx,payload,navigationTurns,
                    online.defersBusinessSpeech(),textEndpoint.supported(),routePreviewEndpoint);
            st.ctx = st.ctx.withAttr(NavigationTurns.CONNECTION,st.navigation.connection())
                    .withAttr(NavigationTurns.READ_ONLY,st.navigation.proposals() ? null : navigationTurns);
            // One anonymous observation per connection. A repeated hello cannot alter the decision.
            if (navigationTurns != null) {
                String protocol = st.navigation.proposals() ? NavigationWire.CAPABILITY
                        : st.navigation.requested() ? "declined" : "legacy";
                try {
                    recorder.record(UUID.randomUUID().toString(), "navigation_handshake", "info",
                            Map.of("protocol",protocol));
                } catch (RuntimeException ignored) {
                    LOG.warn("Navigation handshake telemetry unavailable");
                }
            }
        }
        boolean tripDraftSupported = TRIP_DRAFT_PROTOCOL_VERSION.equals(payload.get("protocolVersion"));
        if (!st.dialogueHandshakeDone) {
            st.dialogueHandshakeDone = true;
            st.conversationScoped = payload.get("capabilities") instanceof List<?> requestedScopes
                    && requestedScopes.contains(CONVERSATION_SCOPE);
            st.dialogueNegotiated = !st.navigation.proposals() && businessDialogue.available()
                    && payload.get("capabilities") instanceof List<?> requested
                    && requested.contains(com.autovoice.server.contracts.BusinessDialogue.CAPABILITY);
            st.requestMemory = st.conversationScoped && payload.get("capabilities") instanceof List<?> memoryCaps
                    && memoryCaps.contains(com.autovoice.server.contracts.RequestMemory.CAPABILITY);
            st.operationCommands = st.dialogueNegotiated && payload.get("capabilities") instanceof List<?> operations
                    && operations.contains(BUSINESS_OPERATION);
            st.orderedTripNegotiated = st.dialogueNegotiated && payload.get("capabilities") instanceof List<?> ordered
                    && ordered.contains(com.autovoice.server.contracts.BusinessDialogue.ORDERED_TRIP_CAPABILITY);
            if (st.dialogueNegotiated && !st.conversationScoped) {
                st.ctx = businessDialogue.connect(st.ctx, UUID.randomUUID().toString());
            }
        }
        boolean routePreviewSupported = st.navigation.preview();
        boolean markdown = payload.get("capabilities") instanceof List<?> replyFormats
                && replyFormats.contains(com.autovoice.server.contracts.Reply.MARKDOWN);
        st.ctx = st.ctx.withAttr(TRIP_DRAFT_CAPABILITY, tripDraftSupported)
                .withAttr(com.autovoice.server.contracts.Reply.MARKDOWN, markdown)
                .withAttr(com.autovoice.server.contracts.BusinessDialogue.ORDERED_TRIP_CAPABILITY,st.orderedTripNegotiated)
                .withAttr(GatewayRoutePreviewEndpoint.CAPABILITY, routePreviewSupported);
        Map<String, Object> ready = new LinkedHashMap<>();
        ready.put("sessionId", st.ctx.sessionId());
        ready.put("language", st.ctx.language());
        ready.put("resumeToken", st.ctx.resumeToken());
        // D15a:明确恢复结果(new/resumed/reset)与候选列表有效性——客户端据此决定
        // 是否清理待选列表;正常恢复且候选有效时应保留列表
        ready.put("sessionState", sessionState);
        ready.put("navigationCandidatesValid", !st.navigation.proposals() && navigationDialog.hasPending(st.ctx));
        ready.put("protocolVersion", tripDraftSupported ? TRIP_DRAFT_PROTOCOL_VERSION : PROTOCOL_VERSION);
        var capabilities = new java.util.ArrayList<String>();
        st.newsEnabled = markdown && allowNews
                && payload.get("capabilities") instanceof List<?> offered && offered.contains(NEWS);
        if (st.newsEnabled) capabilities.add(NEWS);
        if (markdown) capabilities.add(com.autovoice.server.contracts.Reply.MARKDOWN);
        if (ttsEndpoint.supportsStreaming() && payload.get("capabilities") instanceof List<?> ttsFormats
                && ttsFormats.contains(TtsProvider.Streaming.CAPABILITY)) {
            capabilities.add(TtsProvider.Streaming.CAPABILITY);
        }
        if (st.dialogueNegotiated) capabilities.add(com.autovoice.server.contracts.BusinessDialogue.CAPABILITY);
        if (st.requestMemory) capabilities.add(com.autovoice.server.contracts.RequestMemory.CAPABILITY);
        if (st.operationCommands) capabilities.add(BUSINESS_OPERATION);
        if (st.conversationScoped) capabilities.add(CONVERSATION_SCOPE);
        if (st.orderedTripNegotiated) capabilities.add(com.autovoice.server.contracts.BusinessDialogue.ORDERED_TRIP_CAPABILITY);
        if (st.navigation.proposals()) capabilities.add(NavigationWire.CAPABILITY);
        if (st.navigation.text()) capabilities.add(GatewayTextEndpoint.CAPABILITY);
        if (routePreviewSupported) {
            capabilities.add(GatewayRoutePreviewEndpoint.CAPABILITY);
        }
        if (!capabilities.isEmpty()) ready.put("capabilities", capabilities);
        // 时钟同步：携带服务器墙钟毫秒，客户端据此估算时钟偏移（设备端 telemetry 统一换算服务器时钟）
        ready.put("serverTime", System.currentTimeMillis());
        downlink.send(session, "ready", ready);
    }

    private void onNavigationQuery(ConnectionState st, Map<String,Object> request) {
        var connection = st.navigation.connection();
        connection.service().query(connection, request).orTimeout(7,TimeUnit.SECONDS).whenComplete((reply,error) -> {
            if (st.closed || !st.session.isOpen() || connections.get(st.session) != st) return;
            if (error == null) downlink.send(st.session,"navigation_query_result",reply);
            else {
                var failure = new LinkedHashMap<String,Object>();
                for (String key : List.of("sessionId","operationId","navigationContext","action","queryRef"))
                    failure.put(key,request.get(key));
                failure.put("status","UNAVAILABLE");
                downlink.send(st.session,"navigation_query_result",failure);
            }
        });
    }

    private SessionContext requestContext(ConnectionState st, Map<String,Object> payload, boolean text) {
        SessionContext context = st.ctx;
        String error = null;
        com.autovoice.server.contracts.RequestMemory memory = null;
        if (st.requestMemory) {
            try {
                if (!(payload.get("conversationId") instanceof String scope) || !(payload.get("requestId") instanceof String request))
                    throw new IllegalArgumentException("missing request scope");
                memory = com.autovoice.server.contracts.RequestMemory.parse(payload.get("requestMemory"), scope, request);
            } catch (IllegalArgumentException invalid) {
                error = "INVALID_REQUEST";
            }
        } else if (payload.containsKey("requestMemory")) {
            error = "UNSUPPORTED_CAPABILITY";
        }
        if (error == null && st.conversationScoped) {
            if (!context.sessionId().equals(payload.get("sessionId"))) error = "BAD_SESSION";
            else if (!(payload.get("conversationId") instanceof String conversationId) || !validScopeId(conversationId)
                    || !(payload.get("requestId") instanceof String requestId) || !validScopeId(requestId)) {
                error = "INVALID_REQUEST";
            } else {
                // The registry issued this transport session to its owner. A client-selected
                // conversation name alone can never name a provider memory partition.
                String key = context.sessionId() + "\u0000" + conversationId;
                String partition = UUID.nameUUIDFromBytes(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
                context = new SessionContext(partition, context.language(), context.attrs(), context.owner(),
                        "", context.createdAtMs(), context.lastActiveAtMs(), context.expiresAtMs())
                        .withAttr("transportSessionId", context.sessionId())
                        .withAttr("conversationId", conversationId);
                if (st.dialogueNegotiated) {
                    synchronized (st.scopeLock) {
                        if (st.closed) return null;
                        if (st.activeConversation == null || !partition.equals(st.activeConversation.sessionId())) {
                            if (st.activeConversation != null) businessDialogue.disconnect(st.activeConversation);
                            st.activeConversation = businessDialogue.connect(context, UUID.randomUUID().toString());
                        }
                        context = st.activeConversation;
                    }
                }
                context = context.withAttr("requestId", requestId).withAttr("requestMemory", memory);
            }
        } else if (!st.conversationScoped && payload.containsKey("conversationId")) {
            error = "UNSUPPORTED_CAPABILITY";
        }
        com.autovoice.server.contracts.BusinessContext input = null;
        if (payload.containsKey("businessContext")) {
            if (!st.dialogueNegotiated) error = "UNSUPPORTED_CAPABILITY";
            else {
                try { input = com.autovoice.server.contracts.BusinessContext.parse(payload.get("businessContext")); }
                catch (IllegalArgumentException invalid) { error = "INVALID_REQUEST"; }
            }
        }
        if (st.dialogueNegotiated) {
            if (!st.ctx.sessionId().equals(payload.get("sessionId"))) error = "BAD_SESSION";
            if (input != null && List.of("navigationTaskId","navigationTaskRevision","navigationInteractionId","navigationSelectionId","taskDialogVersion").stream().anyMatch(payload::containsKey)) error = "INVALID_REQUEST";
            if (error == null) {
                var status = businessDialogue.validateInput(context, input);
                if (status != com.autovoice.server.contracts.BusinessDialogue.InputStatus.ACCEPTED) error = status.name();
            }
        }
        if (error != null) {
            if (text) downlink.sendTextError(st.session,context,error,"business input context rejected",stringValue(payload.get("segmentId")),stringValue(payload.get("requestId")));
            else {
                st.audioActive=false; st.pcm.reset();
                if(st.activePermit!=null)st.activePermit.revoke(TurnOutputPermit.RevocationReason.CANCELLED);
                if(st.onlineStream!=null)st.onlineStream.cancel();st.onlineStream=null;
                downlink.sendError(st.session,context,error,"business input context rejected",stringValue(payload.get("segmentId")));
            }
            return null;
        }
        context=context.withAttr(com.autovoice.server.contracts.BusinessDialogue.ATTR_CONTEXT,input);
        if (input != null || text || st.navigation.proposals()) {
            for (String key : List.of("navigationTaskId","navigationTaskRevision","navigationInteractionId",
                    "navigationSelectionId","taskDialogVersion")) context = context.withAttr(key,null);
        }
        if (st.navigation.proposals()) context = context.withAttr(NavigationTurns.INPUT,
                GatewayCodec.navigationInput(text ? "text_request" : "audio_start",payload));
        return context;
    }

    private static boolean validScopeId(String value) {
        return !value.isBlank() && value.length() <= 128 && value.chars().noneMatch(Character::isISOControl);
    }

    private void onDialogueEvent(ConnectionState st,Map<String,Object> payload) {
        if(st.ctx==null || !st.ctx.sessionId().equals(payload.get("sessionId"))) {
            downlink.sendError(st.session,st.ctx,"BAD_SESSION","event session does not match connection",null);return;
        }
        if(!st.dialogueNegotiated){downlink.sendError(st.session,st.ctx,"UNSUPPORTED_CAPABILITY","business dialogue not negotiated",null);return;}
        SessionContext context = st.conversationScoped ? st.activeConversation : st.ctx;
        if (st.conversationScoped ? context == null || !context.attrs().get("conversationId").equals(payload.get("conversationId"))
                : payload.containsKey("conversationId")) {
            downlink.sendError(st.session, st.ctx, "CONTEXT_MISSING", "event conversation is not active", null);
            return;
        }
        var fields = new LinkedHashMap<>(payload);
        fields.remove("conversationId");
        fields.put("sessionId", context.sessionId());
        var event=com.autovoice.server.contracts.DialogueEvent.parse(fields);
        synchronized(st.dialogueGate) {
            if(st.closed)return;
            if(event.event()==com.autovoice.server.contracts.DialogueEvent.Type.CLOSE) {
                SegmentWork processing=st.turns.processing(), queued=st.turns.queued();
                if(processing!=null && matchesBusinessTask(processing.ctx(),event))processing.outputPermit().revoke(TurnOutputPermit.RevocationReason.CANCELLED);
                if(queued!=null && matchesBusinessTask(queued.ctx(),event))queued.outputPermit().revoke(TurnOutputPermit.RevocationReason.CANCELLED);
                if(st.activePermit!=null && matchesBusinessTask(st.audioContext,event))st.activePermit.revoke(TurnOutputPermit.RevocationReason.CANCELLED);
            }
            dialogueEndpoint.request(st.session,context,event,st.dialoguePending,st.dialogueGate,
                    ()->connections.get(st.session)==st && !st.closed && st.dialogueNegotiated && st.session.isOpen()
                            && (!st.conversationScoped || st.activeConversation == context));
        }
    }

    private static boolean matchesBusinessTask(SessionContext context,com.autovoice.server.contracts.DialogueEvent event) {
        return context!=null && context.sessionId().equals(event.sessionId()) && context.attrs().get(com.autovoice.server.contracts.BusinessDialogue.ATTR_CONTEXT)
                instanceof com.autovoice.server.contracts.BusinessContext input
                && input.businessTaskId().equals(event.businessTaskId()) && input.businessRevision()==event.baseRevision();
    }

    /** audio_start：未握手不处理；开始累积，记录 utteranceId（优先采纳端侧值，缺失回退自增）与可选 segmentId（reply/error 原样回显）。 */
    private SessionContext attachNews(ConnectionState st, SessionContext ctx, TurnOutputPermit permit) {
        if (!st.newsEnabled) return ctx;
        var endpoint = new NewsStreamEndpoint(permit, frame -> {
            if (st.closed) return;
            if (ctx.attrs().get("newsRequestId") instanceof String requestId) frame.put("requestId", requestId);
            GatewayDownlink.putConversation(frame, ctx);
            downlink.send(st.session, "news_stream", frame);
        });
        return ctx.withAttr(NEWS, endpoint);
    }

    private void onAudioStart(ConnectionState st, Map<String, Object> payload) {
        if (st.ctx == null) {
            return; // 未收到合法 hello 前不处理后续音频
        }
        SessionContext context = requestContext(st, payload, false);
        if (context == null) return;
        st.audioActive = true;
        st.pcm.reset();
        String clientUtteranceId = payload.get("utteranceId") != null
                ? String.valueOf(payload.get("utteranceId")) : null;
        st.utteranceId = clientUtteranceId != null && !clientUtteranceId.isBlank()
                ? clientUtteranceId
                : "u-" + ++st.segmentSeq; // 兼容旧客户端：无 utteranceId 时回退自增
        st.segmentId = payload.get("segmentId") != null ? String.valueOf(payload.get("segmentId")) : null;
        st.activePermit = new TurnOutputPermit(st.utteranceId, st.segmentId);
        st.outputPermits.putIfAbsent(st.utteranceId, st.activePermit);
        st.turnOrder.putIfAbsent(st.utteranceId, st.nextTurnOrder.incrementAndGet());
        st.activeAsrTrace = new AsrTurnTrace(recorder, st.utteranceId, online.id(), NavigationTurns.protects(context));
        // Snapshot before opening ASR: a modern client must prove that the displayed selection
        // belongs to the exact active task. This prevents reconnect from reviving an old server
        // list. Legacy clients keep the old selectionId-only behaviour until they migrate.
        int taskDialogVersion = payload.get("taskDialogVersion") instanceof Number value
                ? value.intValue() : 0;
        if (taskDialogVersion >= 1) {
            String selectionId = stringValue(payload.get("navigationSelectionId"));
            String taskId = stringValue(payload.get("navigationTaskId"));
            String interactionId = stringValue(payload.get("navigationInteractionId"));
            long revision = longValue(payload.get("navigationTaskRevision"));
            boolean exactActiveTask = selectionId != null && !selectionId.isBlank()
                    && selectionId.equals(st.navigationSelectionId)
                    && taskId != null && taskId.equals(st.navigationTaskId)
                    && interactionId != null && interactionId.equals(st.navigationInteractionId)
                    && revision > 0 && revision == st.navigationTaskRevision
                    && navigationDialog.hasAdopted(context, selectionId);
            if (taskId != null && !taskId.isBlank() && !exactActiveTask) {
                sendNavigationContext(st, taskId, revision, interactionId, selectionId, "CONTEXT_MISSING");
                downlink.sendError(st.session, context, "CONTEXT_MISSING",
                        "地点选择已失效，请重新搜索", st.segmentId);
                st.audioActive = false;
                st.activePermit.revoke(TurnOutputPermit.RevocationReason.CANCELLED);
                schedulePermitCleanup(st, st.activePermit);
                if (st.onlineStream != null) st.onlineStream.cancel();
                st.onlineStream = null;
                return;
            }
            context = context
                    .withAttr("taskDialogVersion", 1)
                    .withAttr("navigationTaskId", exactActiveTask ? taskId : "")
                    .withAttr("navigationTaskRevision", exactActiveTask ? revision : 0L)
                    .withAttr("navigationInteractionId", exactActiveTask ? interactionId : "")
                    .withAttr("navigationSelectionId", exactActiveTask ? selectionId : "");
        } else {
            context = context.withAttr("navigationSelectionId",
                    payload.get("navigationSelectionId") instanceof String id ? id : null);
        }
        context = com.autovoice.server.contracts.RequestLocation.replace(context, payload, System.currentTimeMillis());
        if (!st.conversationScoped && !st.navigation.proposals()) st.ctx = context;
        context = attachNews(st, context, st.activePermit);
        st.audioContext = context;
        LOG.info("audio_start_received recordId={} hasLocationContext={} hasCoordinates={} usableFix={}",
                st.utteranceId, payload.containsKey("locationContext"),
                payload.containsKey("latitude") && payload.containsKey("longitude"),
                com.autovoice.server.contracts.RequestLocation.nearbyLocation(context) != null);
        if (st.onlineStream != null) st.onlineStream.cancel();
        try {
            // The streaming provider may prepare a travel task before arbitration finishes.
            // Keep its document outlet, but never release answer audio/text before the gate.
            OnlineAudioSink documentSink = streamSink(st.session, st, context, st.segmentId,
                    st.utteranceId, st.activePermit);
            st.onlineStream = online.openStream(context, st.utteranceId,
                    new OnlineAudioSink() {
                        @Override public void onDocument(String operation, String text) {
                            documentSink.onDocument(operation, text);
                        }
                    },
                    asrSink(st.session, st, context, st.utteranceId, st.segmentId,
                            st.activePermit, st.activeAsrTrace));
            if (st.onlineStream == null) {
                st.activeAsrTrace.useBatch("streaming_unsupported", null);
            }
        } catch (RuntimeException error) {
            st.onlineStream = null;
            st.activeAsrTrace.useBatch("streaming_start_failed", error);
            LOG.warn("streaming ASR start failed; batch fallback on audio_end", error);
        }
        // audio_start only creates a recognition candidate. VAD alone must not supersede the
        // currently processing business turn; ASR/semantic admission calls commitCandidate.
    }

    /**
     * audio_end（M2 异步化）：快照本段上下文（pcm/ctx/utteranceId/segmentId）提交到本连接
     * 串行工作线程，立即返回——WS 消息线程不被最长 safetyTimeoutMs 的处理占死。上一段处理中
     * 再收 audio_end 时保留一个候选段；只有候选经 ASR/语义准入后才作废旧轮。
     */
    private void onAudioEnd(WebSocketSession session, ConnectionState st) {
        if (!st.audioActive || st.ctx == null) {
            return;
        }
        st.audioActive = false;
        byte[] pcm = st.pcm.toByteArray();
        SessionContext ctx = st.audioContext;
        st.audioContext = null;
        String utteranceId = st.utteranceId;
        String segmentId = st.segmentId;
        OnlineSpeechStream onlineStream = st.onlineStream;
        TurnOutputPermit outputPermit = st.activePermit;
        AsrTurnTrace asrTrace = st.activeAsrTrace;
        asrTrace.markFinish();
        st.onlineStream = null;
        SegmentWork work = new SegmentWork(
                pcm, ctx, utteranceId, segmentId, onlineStream, outputPermit, asrTrace, null);
        ConnectionTurnCoordinator.Offer offer = st.turns.offer(work);
        if (offer == ConnectionTurnCoordinator.Offer.START_NOW) {
            submitSegment(session, st, work);
        } else if (offer == ConnectionTurnCoordinator.Offer.REJECTED) {
            outputPermit.revoke(TurnOutputPermit.RevocationReason.CANCELLED);
            schedulePermitCleanup(st, outputPermit);
            if (onlineStream != null) onlineStream.cancel();
            downlink.sendError(session, st.ctx, "BUSY", "candidate queue is full", segmentId);
        }
    }

    private void onTextRequest(WebSocketSession session, ConnectionState st, Map<String, Object> payload) {
        GatewayTextEndpoint.TextRequest request;
        try {
            request = textEndpoint.validate(payload, st.ctx);
        } catch (GatewayTextEndpoint.InvalidTextRequest error) {
            String requestId = stringValue(payload.get("requestId"));
            downlink.sendTextError(session, st.ctx, error.code(), error.getMessage(),
                    stringValue(payload.get("segmentId")),
                    requestId != null && requestId.length() <= 128 ? requestId : null);
            return;
        }
        SessionContext context = requestContext(st, payload, true);
        if (context == null) return;
        TurnKey key = new TurnKey(st.deviceId != null ? st.deviceId : st.ctx.sessionId(), request.requestId());
        long now = System.currentTimeMillis();
        Long previous = acceptedTextRequests.putIfAbsent(key, now + TURN_CACHE_TTL_MS);
        if (previous != null) {
            downlink.sendTextError(session, context, "DUPLICATE_REQUEST",
                    "text request was already accepted and will not be replayed", request.segmentId(), request.requestId());
            return;
        }
        TurnOutputPermit permit = new TurnOutputPermit(request.utteranceId(), request.segmentId());
        if (st.outputPermits.putIfAbsent(request.utteranceId(), permit) != null) {
            acceptedTextRequests.remove(key);
            downlink.sendTextError(session, context, "DUPLICATE_TURN",
                    "utteranceId is already active", request.segmentId(), request.requestId());
            return;
        }
        st.turnOrder.putIfAbsent(request.utteranceId(), st.nextTurnOrder.incrementAndGet());
        context = com.autovoice.server.contracts.RequestLocation.replace(context, payload, now);
        if (!st.conversationScoped && !st.navigation.proposals()) st.ctx = context;
        if (st.newsEnabled) context = attachNews(st, context.withAttr("newsRequestId", request.requestId()), permit);
        SegmentWork work = new SegmentWork(new byte[0], context, request.utteranceId(),
                request.segmentId(), null, permit, null, request);
        ConnectionTurnCoordinator.Offer offer = st.turns.offer(work);
        if (offer == ConnectionTurnCoordinator.Offer.REJECTED) {
            st.outputPermits.remove(request.utteranceId(), permit);
            acceptedTextRequests.remove(key);
            downlink.sendTextError(session, context, "BUSY", "candidate queue is full",
                    request.segmentId(), request.requestId());
            return;
        }
        scheduler.schedule(() -> acceptedTextRequests.remove(key, now + TURN_CACHE_TTL_MS),
                TURN_CACHE_TTL_MS, TimeUnit.MILLISECONDS);
        // Explicit text is established input evidence; it needs no ASR/VAD signal.
        commitCandidate(st, request.utteranceId(), request.segmentId());
        if (offer == ConnectionTurnCoordinator.Offer.START_NOW) submitSegment(session, st, work);
    }

    /** Exact task-context adoption. A late close from a replaced task cannot clear the new task. */
    private void onNavigationSelectionStart(ConnectionState st, Map<String, Object> payload) {
        if (st.ctx == null) return; // 未握手不处理
        String selectionId = payload.get("selectionId") instanceof String id ? id : null;
        String taskId = stringValue(payload.get("taskId"));
        if (taskId == null) {
            // Legacy selectionId-only protocol.
            navigationDialog.adopt(st.ctx, selectionId == null ? "" : selectionId);
            return;
        }
        String interactionId = stringValue(payload.get("interactionId"));
        long revision = longValue(payload.get("taskRevision"));
        boolean active = !(payload.get("active") instanceof Boolean value) || value;
        if (taskId.isBlank() || interactionId == null || interactionId.isBlank() || revision <= 0) return;
        if (active) {
            if (selectionId == null || selectionId.isBlank()) return;
            if (!navigationDialog.adoptExact(st.ctx, selectionId)) {
                sendNavigationContext(st, taskId, revision, interactionId, selectionId, "CONTEXT_MISSING");
                return;
            }
            st.navigationTaskId = taskId;
            st.navigationTaskRevision = revision;
            st.navigationInteractionId = interactionId;
            st.navigationSelectionId = selectionId;
            sendNavigationContext(st, taskId, revision, interactionId, selectionId, "ACCEPTED");
            return;
        }
        if (taskId.equals(st.navigationTaskId) && revision == st.navigationTaskRevision
                && interactionId.equals(st.navigationInteractionId)) {
            navigationDialog.closeExact(st.ctx, st.navigationSelectionId);
            sendNavigationContext(st, taskId, revision, interactionId, st.navigationSelectionId, "CLOSED");
            st.navigationTaskId = null;
            st.navigationTaskRevision = 0;
            st.navigationInteractionId = null;
            st.navigationSelectionId = null;
        }
    }

    private void sendNavigationContext(ConnectionState st, String taskId, long revision,
                                       String interactionId, String selectionId, String status) {
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("taskId", taskId);
        reply.put("taskRevision", revision);
        reply.put("interactionId", interactionId);
        reply.put("selectionId", selectionId);
        reply.put("status", status);
        downlink.send(st.session, "navigation_context_result", reply);
    }

    private static String stringValue(Object value) {
        return value instanceof String text ? text : null;
    }

    private static long longValue(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    /** Client-side ASR/NLU admission for providers whose evidence is established on the device. */
    private void onTurnCommit(ConnectionState st, Map<String, Object> payload) {
        String segmentId = String.valueOf(payload.get("segmentId"));
        String utteranceId = String.valueOf(payload.get("utteranceId"));
        commitCandidate(st, utteranceId, segmentId);
    }

    private void commitCandidate(ConnectionState st, String utteranceId, String segmentId) {
        if (utteranceId == null || utteranceId.isBlank() || segmentId == null || segmentId.isBlank()) return;
        boolean activeCandidate = segmentId.equals(st.segmentId) && utteranceId.equals(st.utteranceId);
        if (!activeCandidate && !st.turns.ownsSegment(segmentId)) return;
        // A completed reply may still have an active travel stream. Revoke it only after this
        // candidate has valid ASR/text admission, never on VAD/audio_start alone.
        long candidateOrder = st.turnOrder.getOrDefault(utteranceId, 0L);
        st.outputPermits.forEach((oldId, permit) -> {
            if (st.turnOrder.getOrDefault(oldId, Long.MAX_VALUE) < candidateOrder
                    && permit.revoke(TurnOutputPermit.RevocationReason.SUPERSEDED)) {
                st.travelReady.remove(oldId);
                online.cancel(st.ctx, oldId);
            }
        });
        SegmentWork processing = st.turns.processing();
        if (processing == null || utteranceId.equals(processing.utteranceId())) return;
        processing.outputPermit().revoke(TurnOutputPermit.RevocationReason.SUPERSEDED);
        online.cancel(processing.ctx(), processing.utteranceId());
        discardDecisions(st, processing.utteranceId());
    }

    private void submitSegment(WebSocketSession session, ConnectionState st, SegmentWork work) {
        st.connExecutor.submit(() -> processSegment(session, st, work));
    }

    private void onCancelTurn(ConnectionState st, Map<String, Object> payload) {
        String segmentId = String.valueOf(payload.get("segmentId"));
        st.outputPermits.forEach((oldId, permit) -> {
            if (segmentId.equals(permit.segmentId()) && permit.revoke(TurnOutputPermit.RevocationReason.CANCELLED)) {
                st.travelReady.remove(oldId);
                online.cancel(st.ctx, oldId);
            }
        });
        SegmentWork processing = st.turns.processing();
        if (processing != null && segmentId.equals(processing.segmentId())) {
            // 仅撤销输出权限并唤醒连接 worker；provider 与仲裁候选继续自然完成。
            processing.outputPermit().revoke(TurnOutputPermit.RevocationReason.CANCELLED);
            online.cancel(processing.ctx(), processing.utteranceId());
            discardDecisions(st, processing.utteranceId());
        } else if (st.turns.ownsSegment(segmentId)) {
            SegmentWork queued = st.turns.removeQueued(segmentId);
            if (queued != null) {
                queued.outputPermit().revoke(TurnOutputPermit.RevocationReason.CANCELLED);
                discardDecisions(st, queued.utteranceId());
                schedulePermitCleanup(st, queued.outputPermit());
                if (queued.inputStream() != null) {
                    try {
                        queued.inputStream().finish();
                    } catch (RuntimeException ignored) {
                        // Output is revoked; provider reports its own normal completion failure.
                    }
                }
            }
        } else if (segmentId.equals(st.segmentId)) {
            // 尚未提交的识别候选也只撤销输出；finish 是正常收尾，不是取消计算。
            if (st.activePermit != null) {
                st.activePermit.revoke(TurnOutputPermit.RevocationReason.CANCELLED);
                discardDecisions(st, st.activePermit.utteranceId());
                schedulePermitCleanup(st, st.activePermit);
            }
            if (st.onlineStream != null) {
                try {
                    st.onlineStream.finish();
                } catch (RuntimeException ignored) {
                    // Provider owns its normal failure path; output is already revoked.
                }
                st.onlineStream = null;
            }
            st.audioActive = false;
        }
    }

    private void onTravelStart(ConnectionState st, Map<String, Object> payload) {
        String utteranceId = stringValue(payload.get("utteranceId"));
        String segmentId = stringValue(payload.get("segmentId"));
        if (st.ctx == null || utteranceId == null || segmentId == null) return;
        TurnOutputPermit permit = st.outputPermits.get(utteranceId);
        if (permit == null || !permit.allowsOutput() || !segmentId.equals(permit.segmentId())
                || !segmentId.equals(st.travelReady.get(utteranceId))) return;
        online.admitTravel(st.ctx, utteranceId);
    }

    /**
     * 工作线程执行段处理：只读快照（不回写 ConnectionState——audioActive 由 onAudioEnd 同步管），
     * 发送走任务线程 session.sendMessage（Spring WS 线程安全）。handleSegment 返回后本段决策事件
     * 已全部入队（arbiter 胜方恒先 sink.log 后 complete，迟到者被 CAS 拒绝），drain 无竞态。
     */
    private void processSegment(WebSocketSession session, ConnectionState st, SegmentWork work) {
        processSegment(session, st, work.pcm(), work.ctx(), work.utteranceId(), work.segmentId(),
                work.inputStream(), work);
    }

    private void processSegment(WebSocketSession session, ConnectionState st, byte[] pcm,
                                SessionContext ctx, String utteranceId, String segmentId,
                                OnlineSpeechStream inputStream, SegmentWork ownedWork) {
        boolean inFlightStarted = false; // D12a:排空计数标志(与 increment 配对递减)
        try {
            if (pcm.length == 0 && ownedWork.textRequest() == null) {
                if (inputStream != null) inputStream.cancel();
                return;
            }
            inFlightTurns.incrementAndGet(); // D12a:在途轮次计数(排空判定)
            inFlightStarted = true;
            TurnKey turnKey = new TurnKey(st.deviceId != null ? st.deviceId : ctx.sessionId(), utteranceId);
            Long completedUntil = completedTurns.get(turnKey);
            if (completedUntil != null && completedUntil > System.currentTimeMillis()) {
                if (inputStream != null) inputStream.cancel();
                if (ownedWork.outputPermit().allowsOutput()) {
                    if (ownedWork.textRequest() != null) {
                        downlink.sendTextError(session, ctx, "DUPLICATE_TURN",
                                "this turn has already completed and will not be replayed",
                                segmentId, ownedWork.textRequest().requestId());
                    } else {
                        downlink.sendError(session, ctx, "DUPLICATE_TURN",
                                "this turn has already completed and will not be replayed", segmentId);
                    }
                }
                return;
            }
            if (completedUntil != null) completedTurns.remove(turnKey, completedUntil);
            SegmentPipeline.SegmentResult result;
            try {
                if (ownedWork.textRequest() != null) {
                    result = textEndpoint.process(ownedWork.textRequest(), ctx,
                            ownedWork.outputPermit().revoked(),
                            streamSink(session, st, ctx, segmentId, utteranceId, ownedWork.outputPermit()), nlu, st.arbiter);
                } else {
                    CompletableFuture<OnlineSpeechResult> onlineCandidate = null;
                    if (inputStream != null) {
                        try {
                            CompletableFuture<OnlineSpeechResult> streamed = inputStream.finish();
                            streamed.whenComplete((value, error) -> {
                                if (error != null) ownedWork.asrTrace().onFailure(error);
                            });
                            onlineCandidate = streamed;
                        }
                        catch (RuntimeException error) {
                            ownedWork.asrTrace().onFailure(error);
                            LOG.warn("streaming ASR finish failed; turn will not be replayed as batch", error);
                            onlineCandidate = CompletableFuture.failedFuture(error);
                        }
                    }
                    result = st.pipeline.handleSegment(pcm, ctx, utteranceId, segmentId,
                            streamSink(session, st, ctx, segmentId, utteranceId, ownedWork.outputPermit()),
                            asrSink(session, st, ctx, utteranceId, segmentId,
                                    ownedWork.outputPermit(), ownedWork.asrTrace()),
                            onlineCandidate, ownedWork.outputPermit().revoked(), ownedWork.asrTrace().transcript);
                }
            } catch (RuntimeException e) {
                if (ownedWork.textRequest() != null) {
                    LOG.warn("text request failed: segment={}", segmentId, e);
                    if (ownedWork.outputPermit().allowsOutput()) {
                        downlink.sendTextError(session, ctx, "TEXT_PROCESS_FAILED",
                                "text request failed", segmentId, ownedWork.textRequest().requestId());
                    }
                    return;
                }
                // 防御：pipeline 保证不抛异常；意外失败仍走兜底话术
                result = new SegmentPipeline.SegmentResult(null, SegmentPipeline.FALLBACK_TEXT, null, null);
            }
            if (result == null || !ownedWork.outputPermit().allowsOutput()) {
                // 会话层已撤销输出：不缓存、不下发决策、不回复；候选仍自然完成。
                drainDecisions(session, st, utteranceId, false);
                return;
            }
            if ((navigationTurns != null || st.navigation.requested())
                    && (GatewayNavigationGuards.navigation(result.intent())
                    || st.navigation.proposals() && result.dialogue() != null)) {
                result = GatewayNavigationGuards.readOnly(result);
            }
            if (!supportsRoutePreview(ctx) && requiresRoutePreview(result.intent())) {
                String message = "请更新应用后查看路线预览。";
                result = new SegmentPipeline.SegmentResult(message, message, null, result.asrText());
            }
            if (!Boolean.TRUE.equals(ctx.attrs().get(TRIP_DRAFT_CAPABILITY)) && requiresTripDraft(result.intent())) {
                String message = "请更新应用后再确认多地点行程。";
                result = new SegmentPipeline.SegmentResult(message, message, null, result.asrText());
            }
            if (result.intent() != null && result.actionId() == null) {
                // Compatibility-only correlation ID for older clients. Current clients authorize
                // execution from their current-turn gate; this ID is not persisted or replayed.
                result = result.withActionId(UUID.randomUUID().toString(), 0L);
            }
            long completedUntilMs = System.currentTimeMillis() + TURN_CACHE_TTL_MS;
            completedTurns.put(turnKey, completedUntilMs);
            scheduler.schedule(() -> completedTurns.remove(turnKey, completedUntilMs),
                    TURN_CACHE_TTL_MS, TimeUnit.MILLISECONDS);
            drainDecisions(session, st, utteranceId, true);
            if (result.navigation() != null) {
                var proposal = result.navigation();
                ownedWork.outputPermit().admit(() -> {
                    if (connections.get(session) != st || st.closed) return;
                    if (!st.navigation.proposals()) {
                        downlink.sendError(session,ctx,"UNSUPPORTED_CAPABILITY","proposal not negotiated",segmentId);
                        return;
                    }
                    downlink.sendNavigation(session,ctx,proposal,segmentId,
                            ownedWork.textRequest() == null ? null : ownedWork.textRequest().requestId(),inputStream != null);
                });
                return;
            }
            if (!result.streamed() && ownedWork.outputPermit().allowsOutput()) {
                if (result.dialogue() != null) {
                    var admittedResult = result;
                    synchronized (st.dialogueGate) {
                        ownedWork.outputPermit().admit(() -> {
                            if (connections.get(session) == st && !st.closed && st.dialogueNegotiated
                                    && businessDialogue.stage(ctx, admittedResult.dialogue())) {
                                if(st.navigationSelectionId!=null && !st.navigationSelectionId.isBlank()) {
                                    navigationDialog.closeExact(ctx,st.navigationSelectionId);
                                    st.navigationSelectionId=null;st.navigationTaskId=null;st.navigationInteractionId=null;st.navigationTaskRevision=0;
                                }
                                downlink.sendReply(session, admittedResult, segmentId,
                                        ownedWork.textRequest() == null ? null : ownedWork.textRequest().requestId(), ctx);
                            }
                        });
                    }
                    return;
                }
                if(!commitNavigationOnAdmit(ctx, result) || !ownedWork.outputPermit().allowsOutput()
                        || connections.get(session)!=st || st.closed)return;
                if (result.intent() != null && "news".equals(result.intent().domain())
                        && "read_briefing".equals(result.intent().intent())) {
                    if (!(ctx.attrs().get(NEWS) instanceof NewsStreamEndpoint news) || !news.arm()) {
                        result = new SegmentPipeline.SegmentResult("新闻暂不可用","新闻暂不可用",null,result.asrText());
                    } else {
                        st.news.put(utteranceId,news);
                        ownedWork.outputPermit().revoked().thenRun(() -> {
                            st.news.remove(utteranceId, news);
                            news.stop();
                        });
                        scheduler.schedule(() -> {
                            if (st.news.remove(utteranceId, news)) news.stop();
                        }, 5, TimeUnit.SECONDS);
                    }
                }
                if (result.intent() != null && "travel".equals(result.intent().domain())
                        && "plan_guide".equals(result.intent().intent())) {
                    st.travelReady.put(utteranceId, segmentId);
                }
                downlink.sendReply(session, result, segmentId,
                        ownedWork.textRequest() == null ? null : ownedWork.textRequest().requestId(), ctx);
            }
        } finally {
            if (inFlightStarted) {
                inFlightTurns.updateAndGet(current -> Math.max(0, current - 1));
            }
            if (ownedWork != null) schedulePermitCleanup(st, ownedWork.outputPermit());
            if (ownedWork != null) {
                SegmentWork next = st.turns.complete(ownedWork);
                if (next != null) submitSegment(session, st, next);
            }
        }
    }

    /** Decision events are turn-owned; a newer audio_start must not clear or inherit another turn's log. */
    private void drainDecisions(WebSocketSession session, ConnectionState st,
                                String utteranceId, boolean emit) {
        for (DecisionEntry entry : st.pendingDecisions) {
            if (!Objects.equals(utteranceId, entry.utteranceId()) || !st.pendingDecisions.remove(entry)) continue;
            if (emit) {
                downlink.send(session, "decision", MAPPER.convertValue(entry,
                        new TypeReference<Map<String, Object>>() {}));
            }
        }
    }

    private static void discardDecisions(ConnectionState st, String utteranceId) {
        st.pendingDecisions.removeIf(entry -> Objects.equals(utteranceId, entry.utteranceId()));
    }

    private void schedulePermitCleanup(ConnectionState st, TurnOutputPermit permit) {
        if (permit == null || permit.utteranceId() == null) return;
        long delayMs = Math.max(120_000, safetyTimeoutMs + nluGraceMs + 1000);
        scheduler.schedule(() -> {
            if (st.outputPermits.remove(permit.utteranceId(), permit)) {
                st.turnOrder.remove(permit.utteranceId());
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private OnlineAudioSink streamSink(WebSocketSession session, ConnectionState st, SessionContext context, String segmentId,
                                       String utteranceId,
                                       TurnOutputPermit outputPermit) {
        return new OnlineAudioSink() {
            private final long startedAtNanos = System.nanoTime();
            private final TravelDocumentInterceptor documentInterceptor = new TravelDocumentInterceptor(
                    () -> allowed() && segmentId.equals(st.travelReady.get(utteranceId)),
                    (operation, text) -> {
                        if (!allowed() || !segmentId.equals(st.travelReady.get(utteranceId))) return;
                        Map<String, Object> payload = new LinkedHashMap<>();
                        payload.put("segmentId", segmentId);
                        payload.put("utteranceId", utteranceId);
                        payload.put("format", "text/markdown");
                        payload.put("operation", operation);
                        payload.put("text", text);
                        GatewayDownlink.putConversation(payload, context);
                        downlink.send(session, "document_stream", payload);
                        if ("complete".equals(operation) || "error".equals(operation)) {
                            st.travelReady.remove(utteranceId, segmentId);
                        }
                    });

            private boolean allowed() {
                return outputPermit.allowsOutput();
            }

            private boolean modelSpeechAllowed() {
                return allowed() && !st.navigation.proposals();
            }

            @Override
            public void onStart(int sampleRate, int channels, String encoding) {
                if (!modelSpeechAllowed()) return;
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("segmentId", segmentId);
                payload.put("mime", "audio/pcm");
                payload.put("sampleRate", sampleRate);
                payload.put("channels", channels);
                payload.put("encoding", encoding);
                GatewayDownlink.putConversation(payload, context);
                downlink.send(session, "audio_reply_start", payload);
            }

            @Override
            public void onChunk(byte[] pcm) {
                if (modelSpeechAllowed() && pcm.length > 0) downlink.sendBinary(session, pcm);
            }

            @Override
            public void onReplyText(String text, boolean isFinal) {
                if (!modelSpeechAllowed() || segmentId == null || text == null || text.isBlank()) return;
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("segmentId", segmentId);
                payload.put("text", text);
                payload.put("isFinal", isFinal);
                GatewayDownlink.putConversation(payload, context);
                downlink.send(session, "reply_partial", payload);
            }

            @Override public void onDocument(String operation, String text) {
                documentInterceptor.accept(operation, text);
            }

            @Override
            public void onComplete(String speakText, Intent intent) {
                onComplete(speakText, intent, "");
            }

            @Override
            public void onComplete(String speakText, Intent intent, String asrText) {
                if (!modelSpeechAllowed()) return;
                if ((navigationTurns != null || st.navigation.requested()) && GatewayNavigationGuards.navigation(intent)) {
                    intent = null;
                    speakText = "当前连接不支持在线导航。";
                }
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("segmentId", segmentId);
                if (speakText != null && !speakText.isBlank()) payload.put("speakText", speakText);
                if (intent != null && (!requiresRoutePreview(intent) || supportsRoutePreview(context))) {
                    payload.put("intent", intent);
                }
                if (asrText != null && !asrText.isBlank()) payload.put("asrText", asrText);
                GatewayDownlink.putConversation(payload, context);
                downlink.send(session, "audio_reply_end", payload);
            }

            @Override
            public void onError(Throwable error) {
                if (!allowed()) return;
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
                String errorType = error == null ? "unknown" : error.getClass().getName();
                String errorMessage = error == null ? "online audio stream aborted"
                        : String.valueOf(error.getMessage());
                LOG.warn("online stream aborted: session={} segment={} elapsedMs={} errorType={} message={}",
                        st.ctx == null ? "" : st.ctx.sessionId(), segmentId, elapsedMs,
                        errorType, errorMessage, error);
                downlink.sendError(session, st.ctx, "ONLINE_STREAM_ABORTED",
                        errorMessage, segmentId);
            }
        };
    }

    /** ASR/PGS 旁路：不经过语义仲裁门，识别一出字就下发；仅拦截取消/过期轮。 */
    private OnlineAsrSink asrSink(WebSocketSession session, ConnectionState st, SessionContext context,
                                  String utteranceId, String segmentId,
                                  TurnOutputPermit outputPermit, AsrTurnTrace asrTrace) {
        return new OnlineAsrSink() {
            private final AtomicBoolean turnEstablishedSent = new AtomicBoolean();

            private boolean active() {
                return segmentId != null && (segmentId.equals(st.segmentId)
                        || st.turns.ownsSegment(segmentId))
                        && outputPermit.allowsOutput();
            }

            @Override public void onTurnEstablished() {
                if (!active() || !turnEstablishedSent.compareAndSet(false, true)) return;
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("segmentId", segmentId);
                GatewayDownlink.putConversation(payload, context);
                downlink.send(session, "asr_turn_started", payload);
            }

            @Override public void onResult(String text, boolean isFinal) {
                asrTrace.onResult(text, isFinal);
                if (!active() || text == null || (isFinal && text.isBlank())) return;
                if (isFinal) commitCandidate(st, utteranceId, segmentId);
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("segmentId", segmentId);
                payload.put("text", text);
                payload.put("isFinal", isFinal);
                GatewayDownlink.putConversation(payload, context);
                downlink.send(session, "asr_partial", payload);
            }

            @Override public void onError(Throwable error) {
                asrTrace.onFailure(error);
            }
        };
    }

    private record TurnKey(String ownerId, String utteranceId) {}

    private record SegmentWork(byte[] pcm, SessionContext ctx, String utteranceId, String segmentId,
                               OnlineSpeechStream inputStream, TurnOutputPermit outputPermit,
                               AsrTurnTrace asrTrace, GatewayTextEndpoint.TextRequest textRequest)
            implements ConnectionTurnCoordinator.WorkIdentity {}


    /** 解码失败时粗判错误码：hello 消息非法 → BAD_HELLO，其余 → INTERNAL。 */
    private static String errorCodeOf(String raw) {
        try {
            JsonNode node = MAPPER.readTree(raw);
            if (node != null && node.isObject() && "hello".equals(node.path("type").asText())) {
                return "BAD_HELLO";
            }
        } catch (Exception ignored) {
            // 无法解析的原始文本：按 INTERNAL 处理
        }
        return "INTERNAL";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castPayload(Map<String, Object> msg) {
        return (Map<String, Object>) msg.get("payload");
    }

    /**
     * 每连接状态。仲裁器与流水线各连接一份；sink 收集本连接待下发的决策事件
     * （CLQ：audio_start 的 clear 与 arbiter 回调 add 跨线程，M2）。
     */
    private final class ConnectionState {
        /** 本连接 WS 会话（B5：pending 占位消息经此下发，eventSink 异步回调需要）。 */
        final WebSocketSession session;
        final Object dialogueGate = new Object();
        volatile boolean closed;
        volatile boolean dialogueNegotiated;
        GatewayNavigationGuards.Negotiated navigation;
        boolean dialogueHandshakeDone;
        boolean conversationScoped;
        final Object scopeLock = new Object();
        volatile SessionContext activeConversation;
        boolean requestMemory;
        volatile boolean operationCommands;
        boolean orderedTripNegotiated;
        final AtomicInteger dialoguePending = new AtomicInteger();

        /** D10a:当前占用配额的主体(未握手为空串,握手认证后迁移到设备标识)。 */
        volatile String quotaSubject = "";
        /** D10a:hello 截止的绝对时刻。 */
        volatile long helloDeadlineAtMs;
        /** D10b:本连接下行预算(慢客户端保护)。 */
        final DownlinkBudget downlinkBudget = new DownlinkBudget(downlinkBudgetBytes);

        ConnectionState(WebSocketSession session) {
            this.session = session;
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

        /** 本连接串行工作线程（M2 / JDK 21 虚拟线程）：audio_end 后的段处理按连接 FIFO 串行执行，不占 OS 线程与 WS 消息线程。 */
        final ExecutorService connExecutor = Executors.newSingleThreadExecutor(
                Thread.ofVirtual().name("gateway-conn-", CONN_SEQ.incrementAndGet()).factory());
        final java.util.concurrent.atomic.AtomicReference<String> routePreviewPending = new java.util.concurrent.atomic.AtomicReference<>();
        final Queue<DecisionEntry> pendingDecisions = new ConcurrentLinkedQueue<>();
        final ConcurrentMap<String, TurnOutputPermit> outputPermits = new ConcurrentHashMap<>();
        final java.util.concurrent.atomic.AtomicLong nextTurnOrder = new java.util.concurrent.atomic.AtomicLong();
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
        String navigationTaskId;
        long navigationTaskRevision;
        String navigationInteractionId;
        String navigationSelectionId;
        volatile TurnOutputPermit activePermit;
        volatile AsrTurnTrace activeAsrTrace;
        final ConnectionTurnCoordinator<SegmentWork> turns = new ConnectionTurnCoordinator<>();
        final RealtimeChatBridge realtimeChat;
        boolean audioActive;
        volatile OnlineSpeechStream onlineStream;
        long segmentSeq;
    }

    /** Spring 销毁 bean 时停止共享线程池；连接级 executor 逐一关闭。 */
    @Override
    public void close() {
        newsWorkers.shutdownNow();
        draining = true;
        connections.keySet().forEach(this::removeConnection);
        completedTurns.clear();
        acceptedTextRequests.clear();
        dialogueEndpoint.close();
        ttsEndpoint.close();
        scheduler.shutdownNow();
    }
}
