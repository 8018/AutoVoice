package com.autovoice.server.gateway;

import com.autovoice.server.contracts.dialogue.DialogueProposal;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.protocol.navigation.NavigationWire;
import com.autovoice.server.contracts.SessionContext;

import java.util.UUID;
import java.util.List;
import java.util.Map;

final class GatewayNavigationGuards {
    private GatewayNavigationGuards() {
    }

    /** Frozen once per transport, including when the client retries hello or a catalog changes. */
    record Negotiated(boolean requested, boolean text, boolean preview, NavigationTurns.Connection connection) {
        boolean proposals() { return connection != null; }
    }

    static Negotiated negotiate(SessionContext session, Map<String,Object> hello, NavigationTurns service,
                                boolean deferred, boolean text, GatewayRoutePreviewEndpoint preview) {
        var offered = hello.get("capabilities") instanceof List<?> list ? list : List.of();
        boolean requested = offered.contains(NavigationWire.CAPABILITY);
        boolean enabled = requested && deferred && service != null && service.available();
        // Before v1, text clients looked only at ready and never offered a text capability.
        return new Negotiated(requested, text && (!requested || offered.contains(GatewayTextEndpoint.CAPABILITY)),
                offered.contains(GatewayRoutePreviewEndpoint.CAPABILITY) && preview.supported(),
                enabled ? new NavigationTurns.Connection(session.sessionId(),UUID.randomUUID().toString(),service) : null);
    }

    static String reject(Negotiated agreement, String type, Map<String,Object> payload) {
        boolean modern = agreement != null && agreement.proposals();
        if (payload.containsKey("navigationProposal") || "navigation_query_result".equals(type)
                || !modern && payload.containsKey("navigationContext"))
            return "UNSUPPORTED_CAPABILITY";
        if (agreement == null) return null;
        if ("text_request".equals(type) && !agreement.text()) return "UNSUPPORTED_CAPABILITY";
        if ("navigation_route_preview".equals(type) && !agreement.preview()) return "UNSUPPORTED_CAPABILITY";
        if (modern && switch (type) {
            case "audio_start","text_request","navigation_route_preview","navigation_query" -> true;
            default -> false;
        }) {
            if (!agreement.connection().sessionId().equals(payload.get("sessionId"))) return "BAD_SESSION";
            if (!payload.containsKey("navigationContext")) return "CONTEXT_MISSING";
        }
        return null;
    }

    /** No map command may bypass the negotiated proposal channel via a generic dialogue. */
    static boolean retired(DialogueProposal proposal) {
        if (proposal == null) return false;
        if ("navigation".equals(proposal.domain())) return true;
        // All v1 business commands are NAVIGATE or NAVIGATE_TRIP.
        return switch (proposal.directive()) {
            case DialogueProposal.Execute ignored -> true;
            case DialogueProposal.Confirm confirm -> confirm.command() != null;
            case DialogueProposal.Select select -> select.candidates().stream().anyMatch(c -> c.command() != null);
            default -> false;
        };
    }

    static boolean navigation(Intent intent) {
        return intent != null && "navigation".equals(intent.domain());
    }

    static SegmentPipeline.SegmentResult readOnly(SegmentPipeline.SegmentResult result) {
        String message = "请在设备上查看并确认目的地。当前连接不支持在线导航。";
        return new SegmentPipeline.SegmentResult(message,message,null,result.asrText());
    }

}
