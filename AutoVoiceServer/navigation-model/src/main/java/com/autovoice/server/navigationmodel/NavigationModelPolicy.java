package com.autovoice.server.navigationmodel;
import com.autovoice.server.contracts.tools.ToolCallTrace;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.dialogue.Reply;

import com.autovoice.server.businesscatalog.BusinessTurn;

import com.autovoice.server.businesscatalog.NavigationTurns;

import com.autovoice.server.navigation.*;

import com.autovoice.server.navigationcap.NavigationLocationPolicy;
import com.autovoice.server.agentloop.AgentToolCall;
import com.autovoice.server.agentloop.AgentToolResult;
import com.autovoice.server.agentloop.ModelToolPolicy;
import com.autovoice.server.businesscatalog.VehicleAgentTools;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.navigationcap.NavigationTrace;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Optional;

/** Stateless policy for location-bound search. Only a turn invocation may issue proposals. */
public enum NavigationModelPolicy implements ModelToolPolicy {
    INSTANCE;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Override public Optional<Reply> beforeAudio(SessionContext context) {
        return NavigationTurns.connection(context) == null ? Optional.empty()
                : Optional.of(Reply.ofText("当前语音模式不支持在线导航，请使用设备端导航。"));
    }

    @Override public List<FunctionTool> visible(List<FunctionTool> tools, SessionContext context) {
        return tools.stream().filter(t -> !ownsTerminal(t.name())).toList();
    }

    @Override public Optional<String> rejection(String name, List<FunctionTool> tools) {
        return ownsTerminal(name)
                ? Optional.of("请先调用 resolve_navigation，根据本轮定位解析目的地") : Optional.empty();
    }

    @Override public String bind(AgentToolCall call, SessionContext context, String input) {
        return NavigationRequestContext.bind(call.name(),call.argumentsJson(),context,input);
    }

    /** A bare model call has no turn-owned evidence and can never return a map action. */
    @Override public Optional<Reply> afterTools(List<AgentToolResult> results, List<FunctionTool> tools) {
        boolean resolved = results.stream().anyMatch(result ->
                NavigationRequestContext.RESOLVE_TOOL.equals(result.call().name()));
        boolean direct = results.stream().anyMatch(result -> ownsTerminal(result.call().name()));
        if (resolved || direct && tools.stream().noneMatch(tool ->
                NavigationRequestContext.RESOLVE_TOOL.equals(tool.name())))
            return Optional.of(Reply.ofText("当前连接不支持在线导航，请在设备上确认。"));
        return Optional.empty();
    }

    @Override public boolean ownsTerminal(String name) {
        return VehicleAgentTools.NAVIGATE.equals(name);
    }

    @Override public ToolCallTrace trace(AgentToolCall call, TelemetryRecorder recorder, String utteranceId, String input) {
        String name = call.name();
        String arguments = call.argumentsJson();
        String actual=arguments;
        if (!NavigationRequestContext.RESOLVE_TOOL.equals(name)) {
            if (!"mcp_tools_execute".equals(name)) return NavigationTrace.NONE;
            try {
                JsonNode wrapper=MAPPER.readTree(arguments);
                if (!NavigationRequestContext.RESOLVE_TOOL.equals(wrapper.path("name").asText())) return NavigationTrace.NONE;
                actual=wrapper.path("arguments").toString();
            } catch (java.io.IOException ignored) { return NavigationTrace.NONE; }
        }
        NavigationTrace trace=NavigationTrace.create(recorder,utteranceId,input);
        trace.arguments("model",actual);
        return trace;
    }

    @Override public String prompt(Channel channel, SessionContext ctx, List<FunctionTool> enabledTools) {
        if (channel == Channel.AUDIO) return audioSearchPolicy(enabledTools) + locationPolicy(ctx,enabledTools);
        String prompt = "";
        boolean hasResolver = enabledTools.stream()
                .anyMatch(t -> "resolve_navigation".equals(t.name()));
        if (hasResolver) {
            if (ctx != null && Boolean.TRUE.equals(ctx.attrs().get(BusinessTurn.EDIT))) {
                prompt += "\n编辑已有行程时，添加或替换站点只调用一次 resolve_navigation。destinations 只放本轮新说的一个地点，"
                        + "例如‘添加途经点万达广场’只查询万达广场。‘爱情广场后添加途经点东湖’只查询东湖。不要补入原站、终点或历史地点。"
                        + "‘万达不要了，再帮我找个加油站’只查加油站，‘把学校换成超市’只查超市。"
                        + "不要把删除对象或插入位置当成新地点，不承诺查到的地点一定在沿途。"
                        + "缺少新地点时询问用户。删除、排序、撤销、确认由设备处理，不能声称已改路。";
            }
            prompt += "\n单目的地导航必须先调用 resolve_navigation 展示候选；本轮不要自行选择候选，"
                    + "也不要直接调用 navigate。用户下一轮明确说序号或名称后才开始导航。"
                    + "多地点导航把所有地点按实际到访顺序放进一次 resolve_navigation。先说终点再说途经点时，终点放最后。例如导航回家先去超市，依次传超市、家。系统会为每站"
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
        String nearbyLocation = com.autovoice.server.businesscatalog.context.RequestLocation.nearbyLocation(ctx);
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
        String point = com.autovoice.server.businesscatalog.context.RequestLocation.nearbyLocation(context);
        if (point == null) return policy;
        String location = policy + "\n车辆坐标(lon,lat,GCJ02)=" + point + ". ";
        return enabledTools.stream().anyMatch(t -> "resolve_navigation".equals(t.name()))
                ? location + "Pass it as resolve_navigation.location; prefer nearby candidates. Preserve stop order."
                : location + "Prefer nearby candidates and preserve stop order.";
    }

    private static String audioSearchPolicy(List<FunctionTool> enabledTools) {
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
