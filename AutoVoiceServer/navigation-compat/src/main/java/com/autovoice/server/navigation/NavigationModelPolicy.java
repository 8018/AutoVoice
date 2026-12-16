package com.autovoice.server.navigation;

import com.autovoice.server.navigationcap.NavigationLocationPolicy;
import com.autovoice.server.agentloop.AgentToolCall;
import com.autovoice.server.agentloop.AgentToolResult;
import com.autovoice.server.agentloop.ModelToolPolicy;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.navigationcap.NavigationTrace;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Compatibility adapter for older tool catalogs. Negotiated sessions override result mapping
 * with their request-owned Invocation. No state, selection or map authorization lives here.
 */
public enum NavigationModelPolicy implements ModelToolPolicy {
    INSTANCE;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Override public Optional<Reply> beforeAudio(SessionContext context) {
        return NavigationTurns.connection(context) == null ? Optional.empty()
                : Optional.of(Reply.ofText("当前语音模式不支持在线导航，请使用设备端导航。"));
    }

    @Override public List<FunctionTool> visible(List<FunctionTool> tools, SessionContext context) {
        if (ToolCapability.Invocation.from(context) == null
                && tools.stream().noneMatch(t -> NavigationCandidateReplies.RESOLVE_TOOL.equals(t.name()))) return tools;
        return tools.stream().filter(t -> !ownsTerminal(t.name())).toList();
    }

    @Override public Optional<String> rejection(String name, List<FunctionTool> tools) {
        return NavigationRequestContext.requiresResolution(name, tools)
                ? Optional.of("请先调用 resolve_navigation，根据本轮定位解析目的地") : Optional.empty();
    }

    @Override public String bind(AgentToolCall call, SessionContext context, String input) {
        return NavigationRequestContext.bind(call.name(),call.argumentsJson(),context,input);
    }

    @Override public Optional<Reply> afterTools(List<AgentToolResult> results, List<FunctionTool> tools) {
        return NavigationCandidateReplies.from(results,tools);
    }

    @Override public boolean ownsTerminal(String name) {
        return VehicleAgentTools.NAVIGATE.equals(name);
    }

    @Override public Reply terminal(String name, String arguments, String source) throws IOException {
        if (!ownsTerminal(name)) throw new IOException("unsupported terminal tool");
        JsonNode args = MAPPER.readTree(arguments);
        String poiname = args.path("poiname").asText("");
        JsonNode lat = args.path("lat");
        JsonNode lon = args.path("lon");
        if (poiname.isBlank() || !lat.isNumber() || !lon.isNumber()) {
            throw new IOException("invalid destination arguments");
        }
        Map<String, SlotValue> slots = new LinkedHashMap<>();
        slots.put(SpeakTexts.SLOT_POINAME, SlotValue.stringValue(poiname));
        slots.put("lat", SlotValue.number(lat.asDouble()));
        slots.put("lon", SlotValue.number(lon.asDouble()));
        JsonNode waypoints = args.path(SpeakTexts.SLOT_WAYPOINTS);
        if (waypoints.isArray() && !waypoints.isEmpty()) {
            // 多目的地（先去A再去B）：逐项校验途经点 poiname/lat/lon 齐备后，整体序列化为
            // JSON 文本走 string 槽——SlotValue 无数组类型，端侧 parseSlots 对数组 value
            // 直接丢弃整个 reply（硬约束），string 槽全链路无损，端侧自行解析。
            for (JsonNode wp : waypoints) {
                if (wp.path("poiname").asText("").isBlank()
                        || !wp.path("lat").isNumber() || !wp.path("lon").isNumber()) {
                    throw new IOException("invalid waypoint arguments");
                }
            }
            slots.put(SpeakTexts.SLOT_WAYPOINTS, SlotValue.stringValue(MAPPER.writeValueAsString(waypoints)));
        }
        Intent intent = Intent.of("1.0", "navigation", "navigate", slots, 1.0,
                source + ".navigate", arguments);
        return Reply.ofAction(intent, source.equals("llm") ? SpeakTexts.speak(intent) : "请查看地图");
    }

    @Override public ToolCallTrace trace(AgentToolCall call, TelemetryRecorder recorder, String utteranceId, String input) {
        String name = call.name();
        String arguments = call.argumentsJson();
        String actual=arguments;
        if (!NavigationCandidateReplies.RESOLVE_TOOL.equals(name)) {
            if (!"mcp_tools_execute".equals(name)) return NavigationTrace.NONE;
            try {
                JsonNode wrapper=MAPPER.readTree(arguments);
                if (!NavigationCandidateReplies.RESOLVE_TOOL.equals(wrapper.path("name").asText())) return NavigationTrace.NONE;
                actual=wrapper.path("arguments").toString();
            } catch (java.io.IOException ignored) { return NavigationTrace.NONE; }
        }
        NavigationTrace trace=NavigationTrace.create(recorder,utteranceId,input);
        trace.arguments("model",actual);
        return trace;
    }

    @Override public String prompt(Channel channel, SessionContext ctx, List<FunctionTool> enabledTools) {
        if (channel == Channel.AUDIO) return navigationDialogPolicy(enabledTools) + locationPolicy(ctx,enabledTools);
        String prompt = "";
        boolean hasResolver = enabledTools.stream()
                .anyMatch(t -> "resolve_navigation".equals(t.name()));
        if (hasResolver) {
            prompt += "\n单目的地导航必须先调用 resolve_navigation 展示候选；本轮不要自行选择候选，"
                    + "也不要直接调用 navigate。用户下一轮明确说序号或名称后才开始导航。"
                    + "多地点导航把所有地点按口述顺序放进一次 resolve_navigation；系统会为每站"
                    + "保留候选并创建草稿，等待用户确认。"
                    + "多条件找地点时，把明确的品牌、类别、具体别名、描述性特征和当前营业要求写进逐站 constraints。"
                    + "先区分目的地、到访目的和地点筛选条件：去明确地点买杯咖啡、喝咖啡、吃饭、接人、送人、逛逛或购物，"
                    + "后半句是到访目的，不能据此给该地点添加 category、feature、brand 或 alias，也不能额外增加一站。"
                    + "例如‘去人民广场买杯咖啡’只查人民广场，constraints 留空，不承诺那里有咖啡；"
                    + "‘先去人民广场喝咖啡，再去火车站接人’只保留这两个明确地点及顺序。"
                    + "只有明确要求找某地附近的咖啡店，才以该地为 reference、咖啡店为搜索目标。"
                    + "明确提出的品牌、当前营业、有摩天轮等真正筛选条件仍须保留，不能当作到访目的忽略。"
                    + "沿途兼容快充、到达保留电量、充电并休息用 chargingPlan。单纯找附近充电站用普通地点查询。"
                    + "工具提示条件未知或缺少规划数据时，按工具结果说明。"
                    + "用户要求预览路线、比较路线、问去某地要多久或多远、或给出路线偏好时，"
                    + "调用 resolve_navigation 并填写 routePreviewPreference，无明确偏好填 DEFAULT，等待用户选择目的地。"
                    + "这些请求禁止调用 navigate。";
        }
        prompt += NavigationLocationPolicy.planningPolicy(ctx);
        String nearbyLocation = com.autovoice.server.contracts.RequestLocation.nearbyLocation(ctx);
        if (nearbyLocation != null) {
            prompt += "\n车辆坐标(lon,lat,GCJ02)=" + nearbyLocation + "。";
            if (hasResolver) {
                prompt += "调用 resolve_navigation 时传 location；候选取附近优先。多站保持口述顺序。";
            } else {
                prompt += "地点候选取附近优先；多站保持口述顺序。";
            }
        }
        if (hasResolver && ctx != null && ctx.language() != null &&
                (ctx.language().equalsIgnoreCase("zh") || ctx.language().toLowerCase(java.util.Locale.ROOT).startsWith("zh-"))) {
            prompt += "\n本会话语言为中文。澄清、拒绝、错误提示和普通回复均使用简体中文，"
                    + "包括没有定位或需要询问城市时；不要切换成英文。";
        }
        return prompt;
    }

    private static String locationPolicy(SessionContext context, List<FunctionTool> enabledTools) {
        String policy = NavigationLocationPolicy.planningPolicy(context);
        String point = com.autovoice.server.contracts.RequestLocation.nearbyLocation(context);
        if (point == null) return policy;
        String location = policy + "\n车辆坐标(lon,lat,GCJ02)=" + point + ". ";
        return enabledTools.stream().anyMatch(t -> "resolve_navigation".equals(t.name()))
                ? location + "Pass it as resolve_navigation.location; prefer nearby candidates. Preserve stop order."
                : location + "Prefer nearby candidates and preserve stop order.";
    }

    private static String navigationDialogPolicy(List<FunctionTool> enabledTools) {
        return enabledTools.stream().anyMatch(t -> "resolve_navigation".equals(t.name()))
                ? "\nFor a single destination, call resolve_navigation first to show candidates. "
                    + "Wait for the user's next-turn ordinal or place-name selection before handing off. "
                    + "For multiple destinations, send every stop in spoken order in one resolve_navigation call. "
                    + "Use 家 or 公司 for the user's saved home or workplace. Never omit a stop or choose "
                    + "one of several matches. The device shows a draft and waits for confirmation before opening the map."
                    + "Put explicit brand, category, feature or alias, and open-now requirements in per-stop constraints. "
                    + "Use chargingPlan for compatible charging along a route, minimum arrival battery, or charging with a rest stop. "
                    + "Report unknown conditions and missing planning inputs as returned by the tool."
                    + "For route preview, route comparison, travel time, distance, or a stated routing preference, "
                    + "call resolve_navigation with routePreviewPreference, using DEFAULT for an unspecified preference. "
                    + "Wait for the user to choose the destination and never call navigate for these requests."
                : "";
    }
}
