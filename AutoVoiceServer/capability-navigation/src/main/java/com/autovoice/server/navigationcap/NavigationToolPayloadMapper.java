package com.autovoice.server.navigationcap;

import com.autovoice.server.businesscatalog.NavigationRoutePreview.Preference;
import com.autovoice.server.navigationcap.NavigationPlaceConstraintService.Constraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.candidates;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.STREET_ADDRESS;

/** Per-invocation wire mapping. No supplier, stage gate, clock or mutable trace. */
final class NavigationToolPayloadMapper {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ObjectNode out = JSON.createObjectNode();
    private final ArrayNode resolved;
    private final Preference previewPreference;
    private final boolean multiStop;
    private final JsonNode requestedConstraints;
    private final boolean excluded;

    NavigationToolPayloadMapper(Preference previewPreference, boolean multiStop, JsonNode requestedConstraints,
                                boolean excluded) {
        this.previewPreference = previewPreference;
        this.multiStop = multiStop;
        this.requestedConstraints = requestedConstraints;
        this.excluded = excluded;
        if (previewPreference != null) out.put("routePreviewPreference", previewPreference.name());
        resolved = out.putArray("destinations");
    }

    static String outcome(String result) throws java.io.IOException {
        JsonNode data = JSON.readTree(result);
        return data.path("blocked").asBoolean()
                ? (NavigationPlaceConstraintService.UNVERIFIED.equals(data.path("message").asText())
                    ? "conditions_unverified" : "capability_unverified")
                : data.has("message") ? "clarification" : "resolved";
    }

    static String tooMany() {
        return JSON.createObjectNode().put("message", "一次最多安排5个地点，请减少地点后重试。").toString();
    }

    static String unsupported(List<String> unsupported) {
        return JSON.createObjectNode().put("blocked", true)
                .put("message", "地图无法核验“" + String.join("、", unsupported)
                        + "”。请补充地点名称，或说明可以放宽哪些条件。")
                .set("unknownConditions", JSON.valueToTree(unsupported)).toString();
    }

    void saved(String name, String reference) {
        resolved.addObject().put("query", name.strip()).put("savedPlace", reference);
    }

    void add(NavigationSearchCriteria search, Constraints conditions, NavigationCandidatePolicy.Result result) {
        ObjectNode item = resolved.addObject().put("query", search.query());
        var matches = result.matches();
        if (result.expanded()) item.put("hubAccess", true);
        switch (result.reason()) {
            case CITY -> out.put("message", "请说要查找的城市。");
            case REFERENCE -> out.put("message", "请说更具体的参考地点名称或地址。");
            case HUB -> out.put("message", "未查到足够的可靠进出点，请说具体的站名、航站楼、广场或停车场。");
            case NONE -> {}
        }
        item.set("candidates", matches);
        if (!multiStop) {
            ObjectNode searchState = search.toJson();
            if (conditions.active()) searchState.set("constraints", requestedConstraints);
            if (previewPreference != null) searchState.put("routePreviewPreference", previewPreference.name());
            out.set("search", searchState);
        }
        if (!matches.isEmpty() && search.isChargingStation()) {
            out.put("availabilityNotice", "充电桩空闲状态未知。");
        }
        if (matches.isEmpty() && conditions.active()) {
            out.put("blocked", true);
            if (!out.has("message")) {
                out.put("message", !excluded ? NavigationPlaceConstraintService.UNVERIFIED
                        : "没有找到更多符合原有条件的候选。");
            }
        }
        if (matches.isEmpty() && !out.has("message")) {
            if (excluded) out.put("message", "没有找到更多候选。");
            else if (!search.entrance().isBlank()) out.put("message", "未找到指定入口，请说完整的入口名称。");
            else if (STREET_ADDRESS.matcher(search.query()).matches()) out.put("message", "未找到这个门牌，请确认完整地址。");
            else out.put("message", "未找到可靠地点，请说更具体的地点名称。");
        }
    }

    String finish() throws java.io.IOException {
        out.put("instruction", out.has("message")
                ? (multiStop ? "不得打开路线。" : "") + out.path("message").asText()
                : multiStop
                    ? "保留每站候选及原有顺序，生成行程草稿并等待用户确认"
                    : resolved.path(0).path("candidates").size() == 1 && previewPreference == null
                        && !resolved.at("/0/candidates/0/poiname").asText().matches(".*(?:机场|[东南西北]站|高铁站|铁路站|火车站)$")
                        && !out.has("availabilityNotice") && !out.path("search").has("constraints")
                        ? "使用已核实的唯一目的地导航" : "向用户展示候选，等待下一轮确认");
        return JSON.writeValueAsString(out);
    }

    static String blocked(String message) {
        return JSON.createObjectNode().put("blocked", true).put("message", message).toString();
    }

}
