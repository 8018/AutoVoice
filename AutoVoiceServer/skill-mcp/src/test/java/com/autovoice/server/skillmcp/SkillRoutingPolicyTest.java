package com.autovoice.server.skillmcp;

import static org.junit.jupiter.api.Assertions.*;

import com.autovoice.server.contracts.skill.SkillRouter;
import java.util.List;
import org.junit.jupiter.api.Test;

class SkillRoutingPolicyTest {
    private static SkillRouter.Decision route(String input, SkillRouter.Context ctx) {
        return SkillRoutingPolicy.route(input, ctx);
    }

    @Test void exclusionsPreserveBuiltinDefaultsAndAlsoBlockCustomAndInheritedMatches() {
        var rules = List.of(
                new SkillRoutingPolicy.RouteMatcher("weather", "w", "天气",
                        new SkillRouter.RoutingSpec(List.of(), List.of("室内"), true)),
                new SkillRoutingPolicy.RouteMatcher("food", "f", "美食",
                        new SkillRouter.RoutingSpec(List.of("美食"), List.of("菜谱"), true)));
        var ctx = new SkillRouter.Context("c", "c", "food", true, "推荐美食",
                false, false, null, null, List.of("weather", "food"));
        assertEquals("weather", SkillRoutingPolicy.route("明天天气如何", ctx, rules).range());
        assertEquals(SkillRouter.Kind.NONE, SkillRoutingPolicy.route("室内温度", ctx, rules).kind());
        assertEquals("food", SkillRoutingPolicy.route("推荐美食", ctx, rules).range());
        assertEquals(SkillRouter.Kind.NONE, SkillRoutingPolicy.route("推荐美食菜谱", ctx, rules).kind());
        assertEquals(SkillRouter.Kind.NONE, SkillRoutingPolicy.route("那菜谱呢", ctx, rules).kind());
        assertEquals("follow_up", SkillRoutingPolicy.route("那川菜呢", ctx, rules).reason());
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

    @Test void frozenRoutingDecisionsIncludeReasonsAndCandidateOrder() {
        var empty = SkillRouter.Context.EMPTY;
        assertEquals(SkillRouter.Decision.system("navigation"), route("导航到天气博物馆", empty));
        assertEquals(SkillRouter.Decision.business("weather", null, "explicit_target"), route("明天下雨吗", empty));
        assertEquals(SkillRouter.Decision.business("datetime", null, "explicit_target"), route("现在几点", empty));
        assertEquals(SkillRouter.Decision.business("news", null, "explicit_target"), route("天气新闻", empty));
        assertEquals(SkillRouter.Decision.chat("chat_request"), route("陪我聊聊", empty));
        assertEquals(SkillRouter.Decision.clarify(List.of("news", "weather", "datetime"), "multiple_business_targets"),
                route("新闻，天气，然后现在几点，再查天气", empty));
        var follow = SkillRouter.Context.followUp("c", "weather", "明天下雨吗");
        assertEquals(SkillRouter.Decision.business("weather", null, "follow_up"), route("那后天呢", follow));
        var cross = new SkillRouter.Context("d", "c", "weather", true, "明天下雨吗",
                false, false, null, null, List.of());
        assertEquals(SkillRouter.Decision.none("no_match"), route("那后天呢", cross));
        var unknown = new SkillRouter.Context("c", "c", "unknown", true, "你好",
                false, false, "unknown", null, List.of());
        assertEquals(SkillRouter.Decision.none("no_match"), route("继续", unknown));
    }

    @Test void customSkillRoutingMatchesKeywordsRespectsExcludesAndFollowUp() {
        var poiMatcher = new SkillRoutingPolicy.RouteMatcher("poi_qa", "amap-poi", "周边美食问答",
                new SkillRouter.RoutingSpec(List.of("推荐美食", "有什么好吃的"), List.of("做法", "菜谱"), true));
        var noFollowMatcher = new SkillRoutingPolicy.RouteMatcher("ride_preview", "amap-ride", "打车估价",
                new SkillRouter.RoutingSpec(List.of("打车多少钱", "叫车估价"), List.of("开发打车应用"), false));
        var matchers = List.of(poiMatcher, noFollowMatcher);

        var hit = SkillRoutingPolicy.route("西湖边有什么好吃的？", SkillRouter.Context.EMPTY, matchers);
        assertEquals(SkillRouter.Kind.BUSINESS, hit.kind());
        assertEquals("poi_qa", hit.range());

        var excluded = SkillRoutingPolicy.route("推荐美食做法教程", SkillRouter.Context.EMPTY, matchers);
        assertEquals(SkillRouter.Kind.NONE, excluded.kind());

        // Hard system protection still wins over custom keywords.
        assertEquals(SkillRouter.Kind.NONE, SkillRoutingPolicy.route("把“有什么好吃的”翻译成英文",
                SkillRouter.Context.EMPTY, matchers).kind());
        assertEquals(SkillRouter.Kind.SYSTEM, SkillRoutingPolicy.route("导航去推荐美食广场",
                SkillRouter.Context.EMPTY, matchers).kind());

        // Conflict between built-in weather and custom poi_qa asks for clarification.
        var conflict = SkillRoutingPolicy.route("查天气然后推荐美食", SkillRouter.Context.EMPTY, matchers);
        assertEquals(SkillRouter.Kind.CLARIFY, conflict.kind());
        assertEquals(List.of("weather", "poi_qa"), conflict.candidates());

        // Follow-up allowed for poi_qa, disallowed for ride_preview.
        var poiFollow = SkillRouter.Context.followUp("c1", "poi_qa", "西湖边有什么好吃的");
        assertEquals("poi_qa", SkillRoutingPolicy.route("那灵隐寺呢", poiFollow, matchers).range());
        var rideFollow = SkillRouter.Context.followUp("c1", "ride_preview", "打车多少钱");
        assertEquals(SkillRouter.Kind.NONE, SkillRoutingPolicy.route("那明天早上呢", rideFollow, matchers).kind());
    }

    @Test void configuredCarControlSkillCanTakeOverBuiltinCarControlFallback() {
        var carMatcher = new SkillRoutingPolicy.RouteMatcher("car_control", "vehicle-skill", "车控技能",
                new SkillRouter.RoutingSpec(List.of("车窗", "开窗", "关窗"), List.of(), false));
        // Without configured car_control matcher, falls back to SYSTEM.
        assertEquals(SkillRouter.Decision.system("car_control"),
                SkillRoutingPolicy.route("打开车窗", SkillRouter.Context.EMPTY, List.of()));
        // With configured car_control matcher, routes to BUSINESS car_control.
        var configured = SkillRoutingPolicy.route("打开车窗", SkillRouter.Context.EMPTY, List.of(carMatcher));
        assertEquals(SkillRouter.Kind.BUSINESS, configured.kind());
        assertEquals("car_control", configured.range());
    }
}
