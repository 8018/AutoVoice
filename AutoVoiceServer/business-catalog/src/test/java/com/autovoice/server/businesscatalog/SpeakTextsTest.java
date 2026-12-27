package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.*;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Locks the operationId-keyed template branches checked by AC-ARCH-5. */
class SpeakTextsTest {

    private static Intent intent(String domain, String intent, Map<String, SlotValue> slots) {
        return Intent.of("1.0", domain, intent, slots, 1.0, "test", null);
    }

    private static String speak(String domain, String intent) {
        return SpeakTexts.speak(intent(domain, intent, Map.of()));
    }

    @Test void invalidDaysNeverAppearInGuideSpeech() {
        for (var days : List.of(SlotValue.number(1.5), SlotValue.number(4), SlotValue.stringValue("2"))) {
            assertEquals("好的，已为您执行", SpeakTexts.speak(intent("travel", "plan_guide",
                    Map.of("city", SlotValue.stringValue("北京"), "days", days))));
        }
    }

    @Test
    void vehicleTemplatesKeepTheirExistingWording() {
        assertEquals("好的，空调已打开", speak("climate", "power_on"));
        assertEquals("好的，空调已关闭", speak("climate", "power_off"));
        assertEquals("好的，车窗已打开", speak("window", "power_on"));
        assertEquals("好的，车窗已关闭", speak("window", "power_off"));
        assertEquals("收到空调指令", speak("climate", "apply"));
        assertEquals(
                "好的，空调温度已调到24度",
                SpeakTexts.speak(intent("climate", "set_temperature",
                        Map.of("temperature", SlotValue.number(24)))));
        assertEquals(
                "好的，空调温度已调到24度",
                SpeakTexts.speak(intent("climate", "set_temperature",
                        Map.of("temperature", SlotValue.number(24).withUnit("celsius"),
                                "zone", SlotValue.enumValue("driver")))));
        assertEquals(
                "好的，已为您调整空调",
                SpeakTexts.speak(intent("climate", "set_temperature", Map.of())));
    }

    @Test
    void conversationNewsAndTravelTemplatesUseCatalogKeys() {
        assertEquals("好呀，想聊什么？", speak("conversation", "enter_chat"));
        assertEquals("好的，已退出闲聊", speak("conversation", "exit_chat"));
        assertEquals("好的，已退出当前对话", speak("conversation", "exit_dialogue"));
        assertEquals("正在整理新闻", speak("news", "read_briefing"));
        assertEquals(
                "正在生成北京2日游攻略",
                SpeakTexts.speak(intent("travel", "plan_guide",
                        Map.of("city", SlotValue.stringValue("北京"),
                                "days", SlotValue.number(2)))));
        assertEquals("好的，已为您执行", speak("travel", "plan_guide"));
    }

    @Test
    void navigationTemplatesHandleStopSingleAndWaypoints() {
        assertEquals("正在请求结束导航", speak("navigation", "stop_navigation"));
        assertEquals(
                "好的，已为您规划去杭州东站的导航",
                SpeakTexts.speak(intent("navigation", "navigate",
                        Map.of("poiname", SlotValue.stringValue("杭州东站"),
                                "lat", SlotValue.number(30.2896),
                                "lon", SlotValue.number(120.2108)))));
        assertEquals(
                "好的，已为您规划先去上海博物馆再去杭州东站的导航",
                SpeakTexts.speak(intent("navigation", "navigate",
                        Map.of("poiname", SlotValue.stringValue("杭州东站"),
                                "lat", SlotValue.number(30.2896),
                                "lon", SlotValue.number(120.2108),
                                "waypoints", SlotValue.stringValue(
                                        "[{\"poiname\":\"上海博物馆\",\"lat\":31.2286,\"lon\":121.4751}]")))));
        assertEquals("好的，已为您打开导航", speak("navigation", "navigate"));
    }

    @Test
    void unknownOperationKeepsTheGenericFallback() {
        assertEquals("好的，已为您执行", speak("unknown", "unknown"));
    }
}
