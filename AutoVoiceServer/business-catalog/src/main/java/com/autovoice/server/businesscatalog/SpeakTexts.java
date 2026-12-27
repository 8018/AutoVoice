package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 车控/对话/资讯播报话术生成（从 DeepSeekLlmProvider 的 speakTemplate 提炼，供 LLM 工具调用与
 * 离线命令两条语义路共用）：规范化 {@link Intent} → 播报文本。
 *
 * <p>分支键就是 {@code domain.intent}（即 shared/contracts/operations.json 的 operationId 与
 * speakTemplateKey）；目录与各端来源由 shared/verify-operations-consistency.mjs 强制对齐。
 * 未知操作/缺参数兜底。</p>
 */
public final class SpeakTexts {

    public static final String CLIMATE_CLARIFICATION = "请再说一次需要的空调设置";
    public static final String NETWORK_FALLBACK = "网络开小差了，请稍后再试";
    public static final String NO_CONFIRMED_DESTINATION = "没有可确认的候选地点，请重新说出目的地。";
    public static final String TOOL_UNAVAILABLE = "工具执行失败，服务不可用";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** temperature 槽位名（与 shared/contracts 的 slots 命名对齐）。 */
    public static final String SLOT_TEMPERATURE = "temperature";

    /** 导航目的地槽位名（spec §4.2：navigation/navigate {poiname, lat, lon}）。 */
    public static final String SLOT_POINAME = "poiname";

    /** 导航途经点槽位名（多目的地"先去A再去B"：string 槽承载 [{poiname,lat,lon}] JSON 文本）。 */
    public static final String SLOT_WAYPOINTS = "waypoints";

    private SpeakTexts() {
    }

    /** 车控/导航意图 → 播报文本；非车控/缺参数时兜底话术。 */
    public static String speak(Intent intent) {
        String operationId = intent.domain() + "." + intent.intent();
        return switch (operationId) {
            case "climate.apply" -> "收到空调指令";
            case "climate.power_on" -> "好的，空调已打开";
            case "climate.power_off" -> "好的，空调已关闭";
            case "climate.set_temperature" -> {
                SlotValue temperature = slot(intent, SLOT_TEMPERATURE);
                yield temperature != null && temperature.value() instanceof Number n
                        ? "好的，空调温度已调到" + formatNumber(n) + "度"
                        : "好的，已为您调整空调";
            }
            case "window.power_on" -> "好的，车窗已打开";
            case "window.power_off" -> "好的，车窗已关闭";
            case "conversation.enter_chat" -> "好呀，想聊什么？";
            case "conversation.exit_chat" -> "好的，已退出闲聊";
            case "conversation.exit_dialogue" -> "好的，已退出当前对话";
            case "news.read_briefing" -> "正在整理新闻";
            case "travel.plan_guide" -> planGuideSpeech(intent);
            case "navigation.stop_navigation" -> "正在请求结束导航";
            case "navigation.navigate" -> navigateSpeech(intent);
            default -> "好的，已为您执行";
        };
    }

    private static SlotValue slot(Intent intent, String name) {
        return intent.slots() == null ? null : intent.slots().get(name);
    }

    private static String navigateSpeech(Intent intent) {
        SlotValue poiname = slot(intent, SLOT_POINAME);
        if (poiname == null || !(poiname.value() instanceof String s) || s.isBlank()) {
            return "好的，已为您打开导航";
        }
        // 多目的地（先去A再去B）：waypoints JSON 文本提取途经点名 → "先去A、B再去终点的导航"
        SlotValue waypoints = slot(intent, SLOT_WAYPOINTS);
        if (waypoints != null && waypoints.value() instanceof String wp && !wp.isBlank()) {
            String names = waypointNames(wp);
            if (!names.isBlank()) {
                return "好的，已为您规划先去" + names + "再去" + s + "的导航";
            }
        }
        return "好的，已为您规划去" + s + "的导航";
    }

    private static String planGuideSpeech(Intent intent) {
        return TravelPlan.fromIntent(intent)
                .map(plan -> "正在生成" + plan.city() + plan.days() + "日游攻略")
                .orElse("好的，已为您执行");
    }

    /** 从 waypoints JSON 文本提取途经点名称（顿号连接）；解析失败/无有效名称 → 空串。 */
    private static String waypointNames(String json) {
        try {
            JsonNode arr = MAPPER.readTree(json);
            if (!arr.isArray() || arr.isEmpty()) {
                return "";
            }
            List<String> names = new ArrayList<>();
            for (JsonNode wp : arr) {
                String name = wp.path("poiname").asText("");
                if (!name.isBlank()) {
                    names.add(name);
                }
            }
            return String.join("、", names);
        } catch (IOException e) {
            return "";
        }
    }

    /** 温度数值展示：24.0 → "24"，24.5 → "24.5"。 */
    private static String formatNumber(Number value) {
        double d = value.doubleValue();
        if (d == Math.floor(d)) {
            return String.valueOf(value.longValue());
        }
        return String.valueOf(value);
    }
}
