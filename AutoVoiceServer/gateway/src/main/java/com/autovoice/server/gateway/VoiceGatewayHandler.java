package com.autovoice.server.gateway;

import com.autovoice.server.contracts.dialogue.BusinessDialogue;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.OnlineTextProvider;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.dialogue.TtsProvider;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 网关 WebSocket 处理器：只保留连接生命周期与帧路由。
 *
 * <ul>
 *   <li>连接准入、hello 鉴权/会话恢复/能力协商 → {@link GatewayHandshakeHandler}；</li>
 *   <li>audio/text 轮次槽、输出许可、取消、段处理与排空 → {@link GatewayTurnCoordinator}；</li>
 *   <li>audio_reply/document/news 流式端点 → {@link GatewayStreamEndpoint}；</li>
 *   <li>WebSocket 回调：解码信封、校验导航输入守卫并分发到对应协作者；</li>
 *   <li>二进制帧交给轮次协作者累积 PCM（或实时聊天旁路）。</li>
 * </ul>
 *
 * <p>非法消息 → 下发 error（hello 类错误码 BAD_HELLO，其余 INTERNAL），不关闭连接。
 * 每连接状态由 {@link GatewayConnection} 持有，握手协作者负责登记与拆除。</p>
 */
public final class VoiceGatewayHandler implements WebSocketHandler, AutoCloseable {

    public static final String PROTOCOL_VERSION = "1.1";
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

    private final GatewayDownlink downlink;
    private final GatewayHandshakeHandler handshake;
    private final GatewayTurnCoordinator turns;
    private final GatewayStreamEndpoint streams;
    private final GatewayDialogueEndpoint dialogueEndpoint;
    private final GatewayTtsEndpoint ttsEndpoint;
    private final GatewayRoutePreviewEndpoint routePreviewEndpoint;
    private final ScheduledExecutorService scheduler;

    /** 已准入连接：帧路由取状态；握手协作者负责登记/拆除记账。 */
    private final ConcurrentMap<WebSocketSession, GatewayConnection> connections = new ConcurrentHashMap<>();

    /** 推荐主构造器：通过 {@link GatewayOptions} Builder 注入参数，替代多层重载的构造器。 */
    public VoiceGatewayHandler(OnlineSpeechProvider online, TtsProvider tts,
                               NluService nlu, SessionRegistry registry,
                               GatewayOptions options) {
        long downlinkBudgetBytes = options.downlinkBudgetBytes() < 1
                ? DEFAULT_DOWNLINK_BUDGET_BYTES : options.downlinkBudgetBytes();
        BusinessDialogue dialogue = options.businessDialogue() == null
                ? BusinessDialogue.NONE : options.businessDialogue();
        this.downlink = new GatewayDownlink((int) Math.min(Integer.MAX_VALUE, downlinkBudgetBytes), session -> {
            GatewayConnection state = connections.get(session);
            return state != null && !state.closed && state.dialogueNegotiated;
        });
        this.scheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "gateway-arbiter");
            t.setDaemon(true);
            return t;
        });
        var textEndpoint = new GatewayTextEndpoint(online instanceof OnlineTextProvider provider ? provider : null);
        this.ttsEndpoint = new GatewayTtsEndpoint(tts, downlink);
        this.routePreviewEndpoint = new GatewayRoutePreviewEndpoint(options.routePreview(), downlink);
        this.dialogueEndpoint = new GatewayDialogueEndpoint(dialogue, downlink, scheduler);
        this.streams = new GatewayStreamEndpoint(downlink, online, scheduler);
        this.handshake = new GatewayHandshakeHandler(options, downlink, registry, online, textEndpoint,
                ttsEndpoint, routePreviewEndpoint, dialogue, scheduler, connections,
                session -> new GatewayConnection(session, downlink, online, dialogue, nlu, options.recorder(),
                        scheduler, options.safetyTimeoutMs(), options.nluGraceMs(), options.realtimeChatProvider()));
        this.turns = new GatewayTurnCoordinator(downlink, online, nlu, textEndpoint, streams, handshake,
                dialogueEndpoint, dialogue, options.recorder(), scheduler, options.drainTimeoutMs(), options.maxAudioBytes());
    }

    /** demo 默认仲裁参数（安全兜底 4s，NLU 宽限期 450ms）；鉴权关、连接上限 32。 */
    public VoiceGatewayHandler(OnlineSpeechProvider online, TtsProvider tts,
                               NluService nlu, SessionRegistry registry) {
        this(online, tts, nlu, registry, GatewayOptions.builder().newsEnabled(false).build());
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        if (!downlink.drain.enter(false)) {
            handshake.admit(session, true);
            return;
        }
        try { handshake.admit(session, turns.isDraining()); }
        finally { downlink.drain.leave(); }
    }

    @Override
    public void handleMessage(WebSocketSession session, WebSocketMessage<?> message) {
        downlink.drain.runPending(() -> dispatch(session, message));
    }

    private void dispatch(WebSocketSession session, WebSocketMessage<?> message) {
        GatewayConnection st = connections.get(session);
        if (st == null) {
            if (!handshake.invited()) downlink.closePolicy(session, "connection not admitted");
            return;
        }
        if (st.rejecting || st.closed) return;
        if (message instanceof BinaryMessage bm) {
            if (handshake.permitted(st, null)) turns.onBinary(st, bm.getPayload());
            return;
        }
        if (!(message instanceof TextMessage tm)) {
            return;
        }
        Map<String, Object> msg;
        String type = null;
        try {
            var envelope = GatewayCodec.envelope(tm.getPayload());
            type = envelope.type();
            if (!handshake.permitted(st, type)) return;
            msg = GatewayCodec.decodeEnvelope(envelope);
        } catch (IllegalArgumentException e) {
            if (!st.ready && handshake.invited()) {
                handshake.transportFailed(session);
                return;
            }
            if ("chat_start".equals(type) || "chat_finish".equals(type)) {
                var payload = GatewayCodec.envelope(tm.getPayload()).payload();
                st.realtimeChat.reject(payload == null ? null : payload.path("chatId").textValue());
                return;
            }
            // Never correlate a malformed payload with a live turn.
            if ("audio_start".equals(type)) turns.sealCapture(st);
            downlink.sendError(session, st.ctx, errorCodeOf(type),
                    handshake.invited() ? "invalid message" : "invalid message: " + e.getMessage(), null);
            return;
        }
        // audio_start checks drain under the capture lock, after identifying retries.
        if (turns.isDraining() && !switch (type) {
            case "audio_start", "audio_end", "turn_commit", "cancel_turn", "chat_finish" -> true;
            default -> false;
        }) return;
        var bodyFields = castPayload(msg);
        if (("audio_start".equals(type) || "text_request".equals(type))
                && st.realtimeChat.rejectOrdinary("audio_start".equals(type))) {
            downlink.rejectInput(st, st.ctx, "BUSY", "realtime chat in progress",
                    stringValue(bodyFields.get("segmentId")), stringValue(bodyFields.get("requestId")),
                    "text_request".equals(type));
            return;
        }
        if ("audio_end".equals(type) && st.realtimeChat.endRejectedAudio(bodyFields.get("sessionId"))) return;
        String rejected = GatewayNavigationGuards.reject(st.navigation,type,bodyFields);
        if (rejected != null) {
            String segment = stringValue(bodyFields.get("segmentId"));
            if ("audio_start".equals(type)) turns.sealCapture(st);
            boolean text = "text_request".equals(type);
            downlink.rejectInput(st, st.ctx, rejected, "input context rejected", segment,
                    text ? stringValue(bodyFields.get("requestId")) : null, text);
            return;
        }
        switch (type) {
            case "navigation_query" -> onNavigationQuery(st, bodyFields);
            case "hello" -> handshake.onHello(session, st, bodyFields);
            case "dialogue_event" -> turns.onDialogueEvent(st, bodyFields);
            case "audio_start" -> turns.onAudioStart(st, bodyFields);
            case "audio_end" -> turns.onAudioEnd(st, bodyFields);
            case "text_request" -> turns.onTextRequest(st, bodyFields);
            case "turn_commit" -> turns.onTurnCommit(st, bodyFields);
            case "context_publish" -> onTaskContext(st, bodyFields, true);
            case "context_close" -> onTaskContext(st, bodyFields, false);
            case "news_start" -> streams.onNewsStart(st, bodyFields);
            case "travel_start" -> streams.onTravelStart(st, bodyFields);
            case "tts_request" -> ttsEndpoint.request(st, st.ctx, bodyFields);
            case "navigation_route_preview" -> {
                routePreviewEndpoint.request(st, st.ctx, st.routePreviewPending, bodyFields);
            }
            case "cancel_turn" -> turns.onCancelTurn(st, bodyFields);
            case "chat_start" -> st.realtimeChat.start(bodyFields);
            case "chat_finish" -> st.realtimeChat.finish(bodyFields);
            default -> {
                // ready/decision/reply/error/bye/tts_response 为服务端消息，客户端不应发送，忽略
            }
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        handshake.transportFailed(session);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus closeStatus) {
        handshake.remove(session);
    }

    @Override
    public boolean supportsPartialMessages() {
        return false;
    }

    /** D12a:进入排空——停止接入新连接,等待在途轮次结束(有期限)。 */
    public void beginDraining() {
        turns.beginDraining();
    }

    /** Safe only after producers, admitted turns and all writer receipts have settled. */
    public boolean drainComplete() {
        return turns.drainComplete();
    }

    public Map<String, Object> drainStatus() {
        return downlink.drain.snapshot();
    }

    /** 握手协作者（包内可见，供按职责拆分的网关测试使用）。 */
    GatewayHandshakeHandler handshake() {
        return handshake;
    }

    /** 轮次协作者（包内可见，供按职责拆分的网关测试使用）。 */
    GatewayTurnCoordinator turnCoordinator() {
        return turns;
    }

    /** 流式端点协作者（包内可见，供按职责拆分的网关测试使用）。 */
    GatewayStreamEndpoint streamEndpoint() {
        return streams;
    }

    private void onNavigationQuery(GatewayConnection st, Map<String,Object> request) {
        var operation = st.beginIndependent("query:" + request.get("operationId"));
        if (operation == null) return;
        var connection = st.navigation.connection();
        operation.navigate(downlink.drain, () -> connection.service().query(connection, request, operation), (reply,error) -> {
            if (st.closed || !st.session.isOpen() || !handshake.isCurrent(st)) return;
            if (error == null) downlink.guarded(st.writer, st, () -> !st.closed).send(st.session,"navigation_query_result",reply);
            else {
                var failure = new LinkedHashMap<String,Object>();
                for (String key : List.of("sessionId","operationId","navigationContext","action","queryRef"))
                    failure.put(key,request.get(key));
                failure.put("status","UNAVAILABLE");
                downlink.guarded(st.writer, st, () -> !st.closed).send(st.session,"navigation_query_result",failure);
            }
        });
    }

    /** context_publish/context_close require task_context_v1 and bind to the connection session. */
    private void onTaskContext(GatewayConnection st, Map<String, Object> payload, boolean publish) {
        if (!st.taskContext) {
            downlink.sendError(st.session, st.ctx, "UNSUPPORTED_CAPABILITY",
                    "task context not negotiated", null);
            return;
        }
        if (st.ctx == null) {
            downlink.sendError(st.session, null, "BAD_SESSION",
                    "connection has no established session", null);
            return;
        }
        String error = publish
                ? st.taskContexts.publish(st.ctx.sessionId(), payload)
                : st.taskContexts.close(st.ctx.sessionId(), payload);
        if (error == null) return;
        String message = switch (error) {
            case "BAD_SESSION" -> "context session does not match connection";
            case "STALE_CONTEXT" -> "context version is not newer than the stored version";
            default -> "invalid task context payload";
        };
        downlink.sendError(st.session, st.ctx, error, message, null);
    }

    /** Spring 销毁 bean 时停止共享线程池；连接级 executor 逐一关闭。 */
    @Override
    public void close() {
        streams.close();
        turns.stopAdmission();
        handshake.closeAll();
        turns.close();
        dialogueEndpoint.close();
        ttsEndpoint.close();
        scheduler.shutdownNow();
    }

    /** 解码失败时粗判错误码：hello → BAD_HELLO，任务上下文形状非法 → INVALID_REQUEST，其余 → INTERNAL。 */
    private static String errorCodeOf(String type) {
        if ("hello".equals(type)) return "BAD_HELLO";
        if ("context_publish".equals(type) || "context_close".equals(type)) return "INVALID_REQUEST";
        return "INTERNAL";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castPayload(Map<String, Object> msg) {
        return (Map<String, Object>) msg.get("payload");
    }

    private static String stringValue(Object value) {
        return value instanceof String text ? text : null;
    }
}
