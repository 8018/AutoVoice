package com.autovoice.server.gateway;

import com.autovoice.server.contracts.BusinessContext;
import com.autovoice.server.contracts.BusinessDialogue;
import com.autovoice.server.contracts.DialogueEvent;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.NavigationDialog;
import com.autovoice.server.contracts.Reply;
import com.autovoice.server.contracts.SessionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;

/**
 * 导航域在网关准入路径上的校验与提交协作者：
 * 从 {@link VoiceGatewayHandler} 中抽离导航意图判断，并以非阻塞方式通知旧对话关闭，
 * 避免准入路径在连接串行工作线程上同步阻塞等待。
 */
final class GatewayNavigationGuards {

    private static final Logger LOG = LoggerFactory.getLogger(GatewayNavigationGuards.class);

    private GatewayNavigationGuards() {
    }

    static boolean requiresTripDraft(Intent intent) {
        if (intent == null || !"navigation".equals(intent.domain())) return false;
        if ("draft_trip".equals(intent.intent())) return true;
        var waypoints = intent.slots().get("waypoints");
        return "navigate".equals(intent.intent()) && waypoints != null
                && waypoints.value() instanceof String value && !value.isBlank();
    }

    static boolean requiresRoutePreview(Intent intent) {
        return intent != null && "navigation".equals(intent.domain())
                && ("preview_routes".equals(intent.intent())
                || (intent.slots() != null && intent.slots().containsKey("routePreviewPreference")));
    }

    static boolean supportsRoutePreview(SessionContext context) {
        return context != null && Boolean.TRUE.equals(
                context.attrs().get(GatewayRoutePreviewEndpoint.CAPABILITY));
    }

    /**
     * 获准输出的导航动作提交：若存在已冻结的 BusinessContext，异步发起 CLOSE(LEGACY_REPLACED)
     * 而不阻塞连接串行线程（移除原 5s 同步 .get() 阻塞）。
     */
    static boolean commitOnAdmit(SessionContext ctx, SegmentPipeline.SegmentResult result,
                                 BusinessDialogue businessDialogue, NavigationDialog navigationDialog) {
        Intent intent = result.intent();
        if (intent == null || ctx == null) return true;
        if ("navigation".equals(intent.domain())
                && ctx.attrs().get(BusinessDialogue.ATTR_CONTEXT) instanceof BusinessContext input) {
            var close = new DialogueEvent(
                    ctx.sessionId(), UUID.randomUUID().toString(),
                    DialogueEvent.Type.CLOSE, input.businessTaskId(), input.businessRevision(),
                    null, null, null, null, null, "LEGACY_REPLACED", null, null);
            try {
                var future = businessDialogue.event(ctx, close);
                if (future != null) {
                    future.whenComplete((ignored, failure) -> {
                        if (failure != null) {
                            LOG.warn("Async close of replaced business dialogue failed taskId={}",
                                    input.businessTaskId(), failure);
                        }
                    });
                }
            } catch (RuntimeException failure) {
                LOG.warn("Failed to dispatch close for replaced business dialogue taskId={}",
                        input.businessTaskId(), failure);
            }
        }
        navigationDialog.commit(ctx, Reply.ofAction(intent,
                result.speakText() == null ? "" : result.speakText()));
        return true;
    }
}
