package com.autovoice.server.skillmanager;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Set;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

/** Only the worker sees raw coordinates. Studio correlates the redacted frame to the frozen test. */
final class StudioNavigationEvidence {
    private StudioNavigationEvidence() {}
    static boolean requested(EvaluationSuiteStore.Case row) {
        if (row.context()==null) return false;
        if (row.context().has("navigationContext")) return true;
        for (var capability:row.context().path("capabilities"))
            if ("navigation_proposal_v1".equals(capability.asText())) return true;
        return false;
    }

    /** Projection for existing candidate assertions only. It never becomes an executable intent. */
    static JsonNode observed(EvaluationSuiteStore.Case row, JsonNode frame) {
        if (!requested(row)) return frame;
        var ref=row.context().path("navigationContext");
        return observed(ref, frame, row.context().path("streamed").asBoolean(false));
    }

    static JsonNode observed(JsonNode ref, JsonNode frame, boolean streamed) {
        // GatewayCodec sends read-only text in a reply even when the input was streamed.
        String type=frame!=null && frame.path("payload").has("navigationProposal")
                && streamed ? "audio_reply_end" : "reply";
        if (frame==null || !type.equals(frame.path("type").asText()) || ref.path("turnId").asText().isBlank()
                || !ref.has("base")) return null;
        var p=frame.path("payload");
        for (String forbidden:List.of("intent","dialogue","actionId","actionExpiresAtMs","navigationContext",
                "navigationSelectionId","navigationTaskId","businessContext"))
            if (p.has(forbidden)) return null;
        if (!p.has("navigationProposal")) return "text".equals(p.path("kind").asText()) ? p : null;
        var proposal=p.path("navigationProposal");
        if (("reply".equals(type) && !"navigation".equals(p.path("kind").asText()))
                || !"RESOLVED".equals(proposal.path("kind").asText())
                || !ref.path("turnId").equals(proposal.path("turnId"))
                || !ref.path("base").equals(proposal.path("base"))
                || !Set.of("SEARCH","NAVIGATE","PREVIEW").contains(proposal.path("purpose").asText())
                || !proposal.path("stops").isArray() || proposal.path("stops").isEmpty()) return null;
        var view=JSON.createObjectNode().put("kind","navigation");
        var choices=view.putArray("candidates");
        for (var stop:proposal.path("stops")) {
            if (stop.path("stopId").asText().isBlank()) return null;
            for (var place:stop.path("candidates")) {
                if (place.path("id").asText().isBlank() || place.path("name").asText().isBlank()
                        || !place.hasNonNull("evidenceRef") || !place.path("point").isObject()) return null;
                choices.addObject().put("name",place.path("name").asText());
            }
        }
        if (choices.isEmpty()) {
            // A single unresolved stop is spoken by the device, not by the gateway.
            var stop = proposal.at("/stops/0");
            if (proposal.path("stops").size() != 1 || !stop.path("missing").isTextual()
                    || stop.path("missing").asText().isBlank() || stop.has("candidates") || stop.has("selected")) return null;
            return view.put("missing", stop.path("missing").asText());
        }
        view.putObject("intent").put("intent","choose_destination");
        return view;
    }
}
