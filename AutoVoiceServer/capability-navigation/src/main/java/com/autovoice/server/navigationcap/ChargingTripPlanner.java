package com.autovoice.server.navigationcap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.autovoice.server.navigation.ChargingPlanningKernel;
import com.autovoice.server.navigation.ChargingPlanningKernel.*;

import java.util.Set;

/** Gates charging requests while the runtime lacks an authorized vehicle and station data source. */
final class ChargingTripPlanner {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> MODES = Set.of("along_route_compatible", "arrival_soc", "charge_and_rest");

    private ChargingTripPlanner() {
    }

    static String resolve(JsonNode arguments, ChargingInputProvider provider) {
        JsonNode request = arguments.path("chargingPlan"), destinations = arguments.path("destinations");
        if (!request.isObject() || !MODES.contains(request.path("mode").asText())) return blocked(unavailableReason(request));
        var keys = request.fieldNames();
        while (keys.hasNext()) if (!Set.of("mode", "minimumArrivalSoc", "minimumRestMinutes", "stopOrder").contains(keys.next()))
            return blocked(unavailableReason(request) + "车辆状态只能由已授权的数据来源提供，不能从模型参数取得。");
        JsonNode soc=request.path("minimumArrivalSoc"), rest=request.path("minimumRestMinutes");
        if ((!soc.isMissingNode() && (!soc.isNumber() || !Double.isFinite(soc.asDouble()))) ||
            (!rest.isMissingNode() && (!rest.isIntegralNumber() || !rest.canConvertToInt()))) return blocked(unavailableReason(request));
        try {
            Snapshot snapshot = provider.current().get();
            if (snapshot == null) return blocked(unavailableReason(request));
            // This calculation seam does not yet verify extra search/routing conditions.
            // Never silently discard them while claiming a constrained energy draft.
            var fields = arguments.fieldNames();
            while (fields.hasNext()) if (!Set.of("destinations", "chargingPlan").contains(fields.next()))
                return blocked("补能规划尚不能核验附加的地点或路线条件，请明确调整条件后重试。");
            if (!request.path("mode").asText().equals("along_route_compatible") &&
                (!destinations.isArray() || destinations.size()!=1 || !destinations.get(0).isTextual() || snapshot.destination()==null ||
                 snapshot.destination().value()==null || !destinations.get(0).asText().strip().equals(snapshot.destination().value().label())))
                return blocked("请求的终点与受信路线不一致，请先确认当前行程终点后重新规划补能。");
            var input = new Request(Mode.valueOf(request.path("mode").asText().toUpperCase(java.util.Locale.ROOT)),
                soc.isMissingNode() ? null : soc.decimalValue(), rest.isMissingNode() ? null : rest.intValue(),
                request.has("stopOrder") ? StopOrder.valueOf(request.path("stopOrder").asText().toUpperCase(java.util.Locale.ROOT)) : null);
            var result = ChargingPlanningKernel.plan(input, snapshot, provider.clock().instant());
            if (!snapshot.equals(provider.current().get())) return blocked("车辆或路线信息已变化，请重新规划补能。");
            if (result.drafts().isEmpty()) return JSON.createObjectNode().put("blocked",true)
                .put("message","补能条件尚未满足，不能保证这次行程可达。")
                .set("unmetConditions", JSON.valueToTree(result.unmet())).toString();
            if (result.drafts().stream().anyMatch(d -> d.validUntil().isBefore(provider.clock().instant())))
                return blocked("补能数据已过期，请重新核验。");
            // Deliberately not destinations/candidates: current device protocol cannot execute an energy draft.
            var out=JSON.createObjectNode().put("requiresConfirmation",true).put("executable",false)
                .put("message","补能规划草稿已计算，仍需核验输入并明确确认。当前尚未接入补能行程执行。")
                .put("instruction","仅说明草稿和限制，不得调用导航或宣称已执行；合成数据不能用于真实行程。");
            out.set("chargingDrafts", JSON.valueToTree(result.drafts().stream().map(ChargingTripPlanner::draftJson).toList()));
            return out.toString();
        } catch (RuntimeException failure) { return blocked("补能数据来源暂时不可用，请稍后重试。"); }
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode draftJson(Draft draft) {
        // This mapper has no Java-time module; timestamps are explicit ISO strings.
        var out=JSON.createObjectNode().put("optionId",draft.optionId()).put("mode",draft.mode().name())
            .put("inputVersion",draft.inputVersion()).put("vehicleVersion",draft.vehicleVersion()).put("routeVersion",draft.routeVersion())
            .put("validUntil",draft.validUntil().toString()).put("synthetic",draft.synthetic())
            .put("requiresConfirmation",draft.requiresConfirmation()).put("readOnly",draft.readOnly());
        out.set("destination",JSON.valueToTree(draft.destination())); out.set("stops",JSON.valueToTree(draft.stops()));
        out.set("sources",JSON.valueToTree(draft.sources()));
        if(draft.arrivalWh()!=null)out.put("arrivalWh",draft.arrivalWh());
        if(draft.arrivalSocPercent()!=null)out.put("arrivalSocPercent",draft.arrivalSocPercent());
        var energy=draft.energy();
        if(energy.capacityWh()!=null)out.put("capacityWh",energy.capacityWh());
        if(energy.initialSocPercent()!=null)out.put("initialSocPercent",energy.initialSocPercent());
        if(energy.minimumArrivalSoc()!=null)out.put("minimumArrivalSoc",energy.minimumArrivalSoc());
        if(energy.minimumRestMinutes()!=null)out.put("minimumRestMinutes",energy.minimumRestMinutes());
        out.set("segmentWh",JSON.valueToTree(energy.segmentWh()));out.set("assumptions",JSON.valueToTree(draft.assumptions()));
        var evidence=out.putArray("evidence");
        for(var fact:draft.evidence())evidence.addObject().put("field",fact.field()).put("unit",fact.unit())
            .put("source",fact.source()).put("sampledAt",fact.sampledAt().toString())
            .put("validUntil",fact.validUntil().toString()).put("synthetic",fact.synthetic());
        return out;
    }
    private static String blocked(String message) { return JSON.createObjectNode().put("blocked",true).put("message",message).toString(); }

    static String unavailableReason(JsonNode request) {
        JsonNode mode = request.path("mode");
        JsonNode target = request.path("minimumArrivalSoc");
        if (!request.isObject() || !mode.isTextual() || !MODES.contains(mode.asText())
                || (target.isMissingNode() && mode.asText().equals("arrival_soc"))
                || (!target.isMissingNode() && (!target.isNumber()
                    || !Double.isFinite(target.asDouble()) || target.asDouble() < 0 || target.asDouble() > 100))) {
            return "请说明要找沿途适配的充电站、规划到达剩余电量，还是安排充电和休息。到达剩余电量请用0到100的百分数表示。";
        }
        if (mode.asText().equals("along_route_compatible")) {
            return "暂时缺少可核验的行驶路线、车辆充电接口和沿途充电桩兼容数据，无法筛出顺路且适配的站点。"
                    + "充电桩空闲状态未知。";
        }
        return "暂时缺少可核验的行驶路线、带采样时间的车辆荷电状态、车辆与充电桩兼容数据以及经验证的能耗，无法规划这次补能。";
    }
}
