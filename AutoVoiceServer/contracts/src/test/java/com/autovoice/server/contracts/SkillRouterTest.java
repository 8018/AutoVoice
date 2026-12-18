package com.autovoice.server.contracts;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class SkillRouterTest {
    private static SkillRouter.Decision route(String input, SkillRouter.Context ctx) {
        return SkillRouter.route(input, ctx);
    }

    @Test void comparisonUsesWeatherButQuotedQuestionsDoNot() {
        var input = "明天苏州和杭州哪儿暖和？按最高温比。";
        assertEquals("weather", route(input, SkillRouter.Context.EMPTY).range());
        assertEquals(SkillRouter.Kind.NONE, route("翻译：" + input, SkillRouter.Context.EMPTY).kind());
        assertEquals(SkillRouter.Kind.SYSTEM, route("导航到最高温度博物馆", SkillRouter.Context.EMPTY).kind());
    }

    @Test void negotiatedRouteEditsStayInNavigationWithoutRequiringTheWordNavigate() {
        var edit = new SkillRouter.Context("c", "c", "", false, "", true, false, null, null, List.of());
        assertEquals("navigation", route("爱情广场后添加途经点东湖。", edit).reason());
        assertEquals("navigation", route("添加途经点上海天气博物馆", edit).reason());
        assertEquals(SkillRouter.Kind.NONE, route("翻译添加途经点东湖", edit).kind());
        assertEquals(SkillRouter.Kind.NONE, route("爱情广场", SkillRouter.Context.EMPTY).kind());
    }

    @Test void navigationAndCarControlKeepSystemOwnership() {
        var nav = route("导航到上海天气博物馆", SkillRouter.Context.EMPTY);
        assertEquals(SkillRouter.Kind.SYSTEM, nav.kind());
        assertEquals("navigation", nav.reason());
        var car = route("别打开车窗。", SkillRouter.Context.EMPTY);
        assertEquals(SkillRouter.Kind.SYSTEM, car.kind());
        assertEquals("car_control", car.reason());
    }

    @Test void translationQuotesAndNonExecutionDoNotActivateBusinessTools() {
        for (String input : List.of("把‘明天需要带伞吗’翻成英文", "把“打开车窗”翻译成英文。",
                "把‘今天有什么新闻’翻译成英文。", "复述一下明天的天气")) {
            var d = route(input, SkillRouter.Context.EMPTY);
            assertEquals(SkillRouter.Kind.NONE, d.kind(), input);
            assertEquals("non_execution", d.reason(), input);
        }
    }

    @Test void singleTargetsRequireRealBusinessIntent() {
        assertEquals(SkillRouter.RANGE_WEATHER, route("我明天去杭州，出门得带伞吗？", SkillRouter.Context.EMPTY).range());
        assertEquals(SkillRouter.RANGE_WEATHER, route("明天北京最高多少度？", SkillRouter.Context.EMPTY).range());
        assertEquals(SkillRouter.RANGE_WEATHER, route("这儿明天下雨吗？", SkillRouter.Context.EMPTY).range());
        assertEquals(SkillRouter.RANGE_DATETIME, route("明天是几月几日，星期几？", SkillRouter.Context.EMPTY).range());
        assertEquals(SkillRouter.RANGE_DATETIME, route("查实际日期", SkillRouter.Context.EMPTY).range());
        assertEquals(SkillRouter.RANGE_NEWS, route("今天有什么新闻？", SkillRouter.Context.EMPTY).range());
        assertEquals(SkillRouter.RANGE_NEWS, route("今天的新闻里提到天气预警了吗？", SkillRouter.Context.EMPTY).range());
        assertEquals(SkillRouter.Kind.NONE, route("杭州", SkillRouter.Context.EMPTY).kind());
        assertEquals(SkillRouter.Kind.NONE, route("明天", SkillRouter.Context.EMPTY).kind());
    }

    @Test void multipleExplicitTargetsAskForClarification() {
        var d = route("查天气再播新闻", SkillRouter.Context.EMPTY);
        assertEquals(SkillRouter.Kind.CLARIFY, d.kind());
        assertEquals(List.of(SkillRouter.RANGE_WEATHER, SkillRouter.RANGE_NEWS), d.candidates());
    }

    @Test void followUpOnlyInheritsInsideValidSameConversationAndNewTargetWins() {
        var follow = new SkillRouter.Context("c1", "c1", "weather", true, "上海明天会下雨吗",
                false, false, null, null, List.of("weather", "datetime"));
        assertEquals("weather", route("那后天呢", follow).range());
        var cross = new SkillRouter.Context("c2", "c1", "weather", true, "上海明天会下雨吗",
                false, false, null, null, List.of("weather"));
        assertEquals(SkillRouter.Kind.NONE, route("那后天呢", cross).kind());
        var expired = new SkillRouter.Context("c1", "c1", "weather", false, "上海明天会下雨吗",
                false, false, null, null, List.of("weather"));
        assertEquals(SkillRouter.Kind.NONE, route("那后天呢", expired).kind());
        var switchTarget = route("那今天几号呢", follow);
        assertEquals(SkillRouter.Kind.BUSINESS, switchTarget.kind());
        assertEquals(SkillRouter.RANGE_DATETIME, switchTarget.range());
        assertEquals(List.of(), switchTarget.candidates());
    }

    @Test void unavailableRangeClarifiesInsteadOfFallingBackToAllTools() {
        var ctx = new SkillRouter.Context("c", "c", "", false, "", false, false, null, null, List.of("weather"));
        var d = route("今天有什么新闻", ctx);
        assertEquals(SkillRouter.Kind.CLARIFY, d.kind());
        assertEquals("range_unavailable", d.reason());
        assertEquals(List.of("news"), d.candidates());
    }

    @Test void explicitSkillAndChatSessionAreScoped() {
        var ctx = new SkillRouter.Context("c", "c", "", false, "", false, false, "weather", "umbrella", List.of());
        var d = route("导航到上海天气博物馆", ctx);
        assertEquals(SkillRouter.Kind.BUSINESS, d.kind());
        assertEquals("explicit_skill", d.reason());
        assertEquals(SkillRouter.Kind.CHAT, route("陪我聊会天", SkillRouter.Context.EMPTY).kind());
        assertEquals(SkillRouter.Kind.CHAT, route("你好", new SkillRouter.Context("c", "c", "", false, "", false, true,
                null, null, List.of())).kind());
        assertEquals(SkillRouter.Kind.NONE, route("你好", SkillRouter.Context.EMPTY).kind());
    }
}
