package com.autovoice.server.gateway;

import com.autovoice.protocol.navigation.NavigationWire;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;
import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.server.businesscatalog.NewsSlot;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.RequestMemory;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.businesscatalog.context.TaskContext;
import com.autovoice.server.contracts.dialogue.TtsProvider;
import com.autovoice.server.businesscatalog.BusinessTurn;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.session.SessionRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.WebSocketSession;

import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * 连接接入与握手：配额准入、hello 截止、鉴权、会话恢复、能力协商与 ready 下发。
 *
 * <p>{@link #connections} 是已准入连接的所有者：消息路由通过 {@link #connection(WebSocketSession)}
 * 取回状态，连接拆除通过 {@link #remove(WebSocketSession)} 完成配额/计数归还并释放上游资源。
 * 每个连接的能力协商只在首次 hello 冻结，重复 hello 不得改变协商结果。</p>
 */
final class GatewayHandshakeHandler {

    private static final Logger LOG = LoggerFactory.getLogger(GatewayHandshakeHandler.class);
    private static final String PROTOCOL_VERSION_1_2 = "1.2";
    private static final String CONVERSATION_SCOPE = "conversation_scope_v1";
    private static final String NEWS = NewsSlot.KEY;

    private final GatewayDownlink downlink;
    private final SessionRegistry registry;
    private final OnlineSpeechProvider online;
    private final GatewayTextEndpoint textEndpoint;
    private final GatewayTtsEndpoint ttsEndpoint;
    private final GatewayRoutePreviewEndpoint routePreviewEndpoint;
    private final BusinessDialogue businessDialogue;
    private final NavigationTurns navigationTurns;
    private final TelemetryRecorder recorder;
    private final ScheduledExecutorService scheduler;
    private final Function<WebSocketSession, GatewayConnection> connectionFactory;

    /** 接入网关（M1）：authEnabled=false → 裸连兼容（本地）；否则 hello 须携带合法 deviceId+authToken。 */
    private final boolean authEnabled;
    private final com.autovoice.server.contracts.invite.VoiceAccess voiceAccess;
    /** 合法设备表 {@code {deviceId: token}}（值不打印，仅 MessageDigest.isEqual 比对）。 */
    private final Map<String, String> authDevices;
    /** 并发连接上限（含所有设备），超限新连接直接 close(4001) 不登记。 */
    private final int maxConnections;
    /** D10a 每设备并发连接配额(未认证连接按空主体单独计数)。 */
    private final ConnectionQuota connectionQuota;
    /** D10a hello 截止:连接建立后该期限内未完成握手即关闭(防止只占名额不握手)。 */
    private final long helloDeadlineMs;
    /** 是否允许在客户端声明 markdown_reply + news_stream_v1 时协商新闻流。 */
    private final boolean allowNews;
    private final boolean allowTerminal;

    /** 原子连接配额；size()+put 不是原子操作，不能作为并发接入守卫。 */
    private final AtomicInteger activeConnections = new AtomicInteger();
    private final ConcurrentMap<WebSocketSession, GatewayConnection> connections;

    GatewayHandshakeHandler(GatewayOptions options, GatewayDownlink downlink, SessionRegistry registry,
                            OnlineSpeechProvider online, GatewayTextEndpoint textEndpoint,
                            GatewayTtsEndpoint ttsEndpoint, GatewayRoutePreviewEndpoint routePreviewEndpoint,
                            BusinessDialogue businessDialogue, ScheduledExecutorService scheduler,
                            ConcurrentMap<WebSocketSession, GatewayConnection> connections,
                            Function<WebSocketSession, GatewayConnection> connectionFactory) {
        voiceAccess = options.voiceAccess();
        this.authEnabled = options.authEnabled() || voiceAccess != null;
        this.authDevices = options.authDevices();
        this.maxConnections = options.maxConnections();
        this.connectionQuota = options.connectionQuota() == null
                ? new ConnectionQuota(VoiceGatewayHandler.DEFAULT_PER_DEVICE_CONNECTIONS)
                : options.connectionQuota();
        this.helloDeadlineMs = options.helloDeadlineMs() < 1
                ? VoiceGatewayHandler.DEFAULT_HELLO_DEADLINE_MS : options.helloDeadlineMs();
        this.allowTerminal = options.turnTerminalEnabled();
        this.allowNews = options.newsEnabled();
        this.navigationTurns = options.navigationTurns();
        this.recorder = options.recorder();
        this.downlink = downlink;
        this.registry = registry;
        this.online = online;
        this.textEndpoint = textEndpoint;
        this.ttsEndpoint = ttsEndpoint;
        this.routePreviewEndpoint = routePreviewEndpoint;
        this.businessDialogue = businessDialogue;
        this.scheduler = scheduler;
        this.connections = connections;
        this.connectionFactory = connectionFactory;
    }

    GatewayDownlink downlink() { return downlink; }

    private boolean stopping;

    /** 准入一条新连接；任何策略拒绝都只关闭该连接并返回 null。 */
    GatewayConnection admit(WebSocketSession session, boolean draining) {
        String rejection;
        synchronized (this) {
            if (connections.containsKey(session)) return null;
            if (draining || stopping) rejection = "server draining";
            else if (activeConnections.get() >= maxConnections) rejection = "connection limit reached";
            else if (!connectionQuota.tryAcquire("")) rejection = "connection quota reached";
            else {
                try {
                    var state = connectionFactory.apply(session);
                    state.invited = invited();
                    state.helloDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(helloDeadlineMs);
                    var pending = new WeakReference<>(state);
                    scheduler.schedule(() -> {
                        var active = pending.get();
                        if (active != null) Thread.startVirtualThread(() -> expire(active));
                    }, helloDeadlineMs, TimeUnit.MILLISECONDS);
                    state.writer = downlink.register(session, state.epoch, handle -> writerFailed(state));
                    activeConnections.incrementAndGet();
                    connections.put(session, state);
                    return state;
                } catch (RuntimeException failure) {
                    connectionQuota.release("");
                    throw failure;
                }
            }
        }
        downlink.closePolicy(session, rejection);
        return null;
    }

    /** 已准入连接的当前状态；未准入返回 null。 */
    GatewayConnection connection(WebSocketSession session) {
        return connections.get(session);
    }

    /** 该连接状态是否仍是本处理器登记在册的实例（防止过期回调影响重建后的同名连接）。 */
    boolean isCurrent(GatewayConnection state) {
        return connections.get(state.session) == state;
    }

    /** D10a:握手截止检查(幂等:已握手/已关闭时 no-op);包私有便于确定性测试。 */
    void enforceHelloDeadline(WebSocketSession session) {
        GatewayConnection st = connections.get(session);
        if (st != null) expire(st);
    }

    private void expire(GatewayConnection st) {
        synchronized (this) {
            if (st.ctx != null || System.nanoTime() - st.helloDeadlineNanos < 0 || !detach(st)) return;
        }
        finish(st, "hello deadline exceeded");
    }

    private synchronized boolean detach(GatewayConnection st) {
        if (st == null || !isCurrent(st)) return false;
        st.closed = true;
        if (st.lease != null) st.lease.stop();
        downlink.release(st.writer);
        activeConnections.decrementAndGet();
        connectionQuota.release(st.quotaSubject);
        connections.remove(st.session, st);
        return true;
    }

    private void finish(GatewayConnection st, String reason) {
        try { st.close(); }
        finally { if (reason != null) downlink.closePolicy(st.session, reason); }
    }

    private void writerFailed(GatewayConnection st) {
        if (!detach(st)) return;
        Thread.startVirtualThread(() -> downlink.closePolicy(st.session, "writer failed"));
        st.close();
    }

    void transportFailed(WebSocketSession session) {
        var st = connections.get(session);
        if (detach(st)) finish(st, "transport failed");
    }

    GatewayConnection remove(WebSocketSession session) {
        var st = connections.get(session);
        if (!detach(st)) return null;
        finish(st, null);
        return st;
    }

    void closeAll() {
        synchronized (this) { stopping = true; }
        for (var st : List.copyOf(connections.values())) {
            if (detach(st)) {
                Thread.startVirtualThread(() -> downlink.closePolicy(st.session, "server stopping"));
                st.close();
            }
        }
    }

    private void reject(GatewayConnection st, String code, String message, String reason) {
        st.rejecting = true;
        if (voiceAccess != null) {
            // A stuck error write must not retain the member or pending slot.
            scheduler.schedule(() -> Thread.startVirtualThread(() -> terminate(st, reason)), 1, TimeUnit.SECONDS);
        }
        try {
            downlink.bind(st.writer, st, () -> OutboundFrame.Claim.SEND, result -> {
                if (result == OutboundFrame.Result.WRITTEN) {
                    st.writer.writer.invalidate(ConnectionWriter.Cause.CLOSED);
                    Thread.startVirtualThread(() -> {
                        if (detach(st)) finish(st, reason);
                    });
                }
            }, false).sendError(st.session, st.ctx, code, message, st.segmentId);
        } catch (RuntimeException failure) {
            st.writer.writer.invalidate(ConnectionWriter.Cause.FAILURE);
        }
    }

    private synchronized boolean authenticate(GatewayConnection st, String deviceId) {
        if (!isCurrent(st) || !connectionQuota.tryAcquire(deviceId)) return false;
        connectionQuota.release(st.quotaSubject);
        st.quotaSubject = deviceId;
        st.deviceId = deviceId;
        return true;
    }

    /**
     * hello：接入策略校验（M1，authEnabled 时）→ SessionRegistry 取会话，不存在则新建 →
     * 回 ready（sessionId 以服务端采纳为准）。鉴权失败：error(BAD_AUTH) + close(4001)。
     */
    boolean invited() { return voiceAccess != null; }

    boolean permitted(GatewayConnection st, String type) {
        if (voiceAccess == null) return true;
        if ("hello".equals(type)) {
            if (st.helloStarted.compareAndSet(false, true)) return true;
        } else if (st.ready) return true;
        terminate(st, "BAD_AUTH");
        return false;
    }

    private void terminate(GatewayConnection st, String reason) {
        if (!detach(st)) return;
        if (st.ctx != null && !"QUOTA_EXCEEDED".equals(reason)) registry.remove(st.ctx.sessionId());
        Thread.startVirtualThread(() -> downlink.closePolicy(st.session, reason));
        Thread.startVirtualThread(st::close);
    }

    private boolean bindTicket(GatewayConnection st, Map<String, Object> payload) {
        if (!(payload.get("deviceId") instanceof String device) || device.isBlank()
                || !(payload.get("authToken") instanceof String ticket) || ticket.isBlank()) {
            reject(st, "BAD_AUTH", "missing credentials", "BAD_AUTH");
            return false;
        }
        try {
            var identity = voiceAccess.consume(ticket, device);
            if (!device.equals(identity.deviceId()) || identity.memberId().isBlank() || !voiceAccess.active(identity)) {
                reject(st, "DEVICE_REVOKED", "inactive device", "DEVICE_REVOKED");
                return false;
            }
            synchronized (this) {
                if (!isCurrent(st)) return false;
                if (connectionQuota.tryAcquire(identity.memberId())) {
                    connectionQuota.release(st.quotaSubject);
                    st.quotaSubject = identity.memberId();
                    st.deviceId = device;
                    st.lease = new VoiceLease(voiceAccess, identity, reason -> terminate(st, reason), scheduler);
                    return true;
                }
            }
            reject(st, "TOO_MANY_CONNECTIONS", "member connection limit", "TOO_MANY_CONNECTIONS");
        } catch (com.autovoice.server.contracts.invite.InviteDenied denied) {
            String code = "device_revoked".equals(denied.code()) ? "DEVICE_REVOKED" : "BAD_AUTH";
            reject(st, code, "ticket denied", code);
        } catch (RuntimeException unavailable) {
            terminate(st, "ACCESS_UNAVAILABLE");
        }
        return false;
    }

    void onHello(WebSocketSession session, GatewayConnection st, Map<String, Object> payload) {
        if (voiceAccess != null) {
            if (!bindTicket(st, payload)) return;
        } else if (authEnabled) {
            String deviceId = payload.get("deviceId") != null ? String.valueOf(payload.get("deviceId")) : null;
            String authToken = payload.get("authToken") != null ? String.valueOf(payload.get("authToken")) : null;
            String expected = deviceId == null ? null : authDevices.get(deviceId);
            if (expected == null || authToken == null
                    || !MessageDigest.isEqual(authToken.getBytes(StandardCharsets.UTF_8),
                                              expected.getBytes(StandardCharsets.UTF_8))) {
                LOG.warn("auth failed for deviceId={} session={}", deviceId, session.getId());
                reject(st, "BAD_AUTH", "invalid device credentials", "bad auth");
                return;
            }
            // A WebSocket connection has one authenticated principal for its whole lifetime.
            // A second hello may be an idempotent retry, but must never switch the principal
            // while retaining the first principal's SessionContext.
            if (st.deviceId != null && !st.deviceId.equals(deviceId)) {
                LOG.warn("principal switch denied for session {}", session.getId());
                reject(st, "PRINCIPAL_SWITCH_DENIED", "authenticated principal cannot change on an existing connection", "principal switch denied");
                return;
            }
            // D10a:按设备主体重新配额(失败即拒绝:同一设备连接数超限)
            if (st.deviceId == null) {
                if (!authenticate(st, deviceId)) {
                    LOG.warn("per-device connection quota reached, rejecting device {}", deviceId);
                    reject(st, "TOO_MANY_CONNECTIONS", "too many connections for this device", "per-device quota reached");
                    return;
                }
            }
            LOG.info("authenticated device {} session {}", deviceId, session.getId());
        }
        String owner = st.lease == null ? st.deviceId : st.lease.owner();
        String sessionState = "new"; // D15a:new | resumed | reset
        if (st.ctx == null) {
            Object sessionIdRaw = payload.get("sessionId");
            String sessionId = sessionIdRaw == null ? null : String.valueOf(sessionIdRaw);
            if (authEnabled && sessionId != null && !sessionId.isBlank()) {
                // D02a：鉴权开启时按所有者 + 恢复凭据恢复会话,恢复凭据不写日志
                String resumeToken = payload.get("resumeToken") != null
                        ? String.valueOf(payload.get("resumeToken")) : null;
                SessionRegistry.ResumeResult result = registry.resume(sessionId, owner, resumeToken);
                switch (result) {
                    case OK -> {
                        st.ctx = registry.get(sessionId);
                        if (st.ctx == null) { terminate(st, "SESSION_RECOVER_DENIED"); return; }
                        sessionState = "resumed";
                    }
                    case NOT_FOUND -> st.ctx = registry.create(VoiceGatewayHandler.DEFAULT_LANGUAGE, owner);
                    case EXPIRED -> {
                        // D15a:过期会话明确报告 reset(而非直接关闭)——客户端据此清理本地
                        // 状态(会话/候选列表),避免界面继续显示服务端已不认识的列表
                        LOG.warn("session expired for deviceId={}; issuing reset", st.deviceId);
                        st.ctx = registry.create(VoiceGatewayHandler.DEFAULT_LANGUAGE, owner);
                        sessionState = "reset";
                    }
                    case OWNER_MISMATCH, BAD_CREDENTIAL -> {
                        LOG.warn("session recovery denied for deviceId={}", st.deviceId);
                        reject(st, "SESSION_RECOVER_DENIED", "session ownership or recovery credential invalid", "session recovery denied");
                        return;
                    }
                }
            } else {
                // 兼容路径:鉴权关闭(demo/本地)时按 sessionId 直接恢复,行为与历史一致
                SessionContext ctx = authEnabled ? null : registry.get(sessionId == null ? "" : sessionId);
                if (ctx == null) {
                    ctx = authEnabled
                            ? registry.create(VoiceGatewayHandler.DEFAULT_LANGUAGE, owner)
                            : registry.create(VoiceGatewayHandler.DEFAULT_LANGUAGE);
                } else if (sessionId != null && !sessionId.isBlank()) {
                    sessionState = "resumed";
                }
                st.ctx = ctx;
            }
        }
        if (st.closed) {
            if (voiceAccess != null) registry.remove(st.ctx.sessionId());
            return;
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
        boolean useVersion12 = PROTOCOL_VERSION_1_2.equals(payload.get("protocolVersion"));
        if (!st.dialogueHandshakeDone) {
            st.dialogueHandshakeDone = true;
            st.conversationScoped = payload.get("capabilities") instanceof List<?> requestedScopes
                    && requestedScopes.contains(CONVERSATION_SCOPE);
            st.dialogueNegotiated = !st.navigation.proposals() && businessDialogue.available()
                    && payload.get("capabilities") instanceof List<?> requested
                    && requested.contains(BusinessDialogue.CAPABILITY);
            var offered = payload.get("capabilities") instanceof List<?> list ? list : List.of();
            st.realtimeChat.negotiate(offered);
            st.terminalOffered = allowTerminal && offered.contains(TurnCompletion.CAPABILITY);
            st.turnContext = offered.contains(BusinessTurn.CAPABILITY);
            st.taskContext = offered.contains(TaskContext.CAPABILITY);
            st.navigationEdit = st.turnContext && st.navigation.proposals() && offered.contains(BusinessTurn.EDIT);
            st.requestMemory = st.conversationScoped && payload.get("capabilities") instanceof List<?> memoryCaps
                    && memoryCaps.contains(RequestMemory.CAPABILITY);
            if (st.dialogueNegotiated && !st.conversationScoped) {
                st.ctx = businessDialogue.connect(st.ctx, UUID.randomUUID().toString());
            }
        }
        boolean routePreviewSupported = st.navigation.preview();
        boolean markdown = payload.get("capabilities") instanceof List<?> replyFormats
                && replyFormats.contains(Reply.MARKDOWN);
        st.ctx = st.ctx.withAttr(Reply.MARKDOWN, markdown)
                .withAttr(GatewayRoutePreviewEndpoint.CAPABILITY, routePreviewSupported);
        Map<String, Object> ready = new LinkedHashMap<>();
        ready.put("sessionId", st.ctx.sessionId());
        ready.put("language", st.ctx.language());
        ready.put("resumeToken", st.ctx.resumeToken());
        ready.put("sessionState", sessionState);
        ready.put("protocolVersion", useVersion12 ? PROTOCOL_VERSION_1_2 : VoiceGatewayHandler.PROTOCOL_VERSION);
        var capabilities = new ArrayList<String>();
        st.newsEnabled = markdown && allowNews
                && payload.get("capabilities") instanceof List<?> offered && offered.contains(NEWS);
        if (st.realtimeChat.negotiated()) capabilities.add(RealtimeChatBridge.CAPABILITY);
        if (st.terminalOffered) capabilities.add(TurnCompletion.CAPABILITY);
        if (st.newsEnabled) capabilities.add(NEWS);
        if (markdown) capabilities.add(Reply.MARKDOWN);
        if (ttsEndpoint.supportsStreaming() && payload.get("capabilities") instanceof List<?> ttsFormats
                && ttsFormats.contains(TtsProvider.Streaming.CAPABILITY)) {
            capabilities.add(TtsProvider.Streaming.CAPABILITY);
        }
        if (st.dialogueNegotiated) capabilities.add(BusinessDialogue.CAPABILITY);
        if (st.turnContext) capabilities.add(BusinessTurn.CAPABILITY);
        if (st.taskContext) capabilities.add(TaskContext.CAPABILITY);
        if (st.navigationEdit) capabilities.add(BusinessTurn.EDIT);
        if (st.requestMemory) capabilities.add(RequestMemory.CAPABILITY);
        if (st.conversationScoped) capabilities.add(CONVERSATION_SCOPE);
        if (st.navigation.proposals()) capabilities.add(NavigationWire.CAPABILITY);
        if (st.navigation.text()) capabilities.add(GatewayTextEndpoint.CAPABILITY);
        if (routePreviewSupported) {
            capabilities.add(GatewayRoutePreviewEndpoint.CAPABILITY);
        }
        if (!capabilities.isEmpty()) ready.put("capabilities", capabilities);
        // 时钟同步：携带服务器墙钟毫秒，客户端据此估算时钟偏移（设备端 telemetry 统一换算服务器时钟）
        ready.put("serverTime", System.currentTimeMillis());
        st.ready = true;
        downlink.send(session, "ready", ready);
        st.turnTerminal = st.terminalOffered;
    }
}
