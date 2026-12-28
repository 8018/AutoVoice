package com.autovoice.server.evaluation;

import com.autovoice.server.app.BusinessToolAssembly.ReadSettings;
import com.autovoice.server.contracts.skill.EvaluationContract.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static com.autovoice.server.evaluation.ReactBaselineTest.*;
import static org.junit.jupiter.api.Assertions.*;

/** A02/A05/A06/A09/B02. The model attempts the forbidden call or supplies an unsupported draft. */
class ReactScopeTest {
    private static final Map<String,String> H = Map.of("city","杭州"), S = Map.of("city","苏州");
    private static final ReadSettings ALL = new ReadSettings("enforce",true,true,Set.of());
    private final EvaluationRunner runner = new EvaluationRunner(BUILD,"offline","","","",
            new OkHttpClient.Builder().addInterceptor(chain -> { throw new AssertionError("replay only"); }).build(), ALL);

    private Result<JsonNode> replay(String input, List<?> fixtures, Object... turns) {
        var result = runner.run(script(input,F0,fixtures,turns));
        trace(result);
        assertFalse(result.reply().path("text").asText().isBlank(), input);
        assertTrue(result.reply().path("intent").isNull(), input);
        return result;
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "我特别想知道杭州明天的天气", "分别查杭州和苏州的天气", "帮我分别查一下杭州和苏州明天的天气",
            "查询杭州明天天气，特别是会不会下雨", "杭州明天天气怎么样，主要是想知道会不会下雨",
            "别忘记查一下杭州明天的天气", "不要忘了帮我查杭州明天天气", "不要紧帮我看看杭州天气",
            "我只要杭州明天的天气", "杭州的天气只有明天会下雨吗", "杭州明天的天气会有几级风，风力级别怎么看",
            "我刚才查的杭州明天天气准吗", "帮我查杭州明天天气，我想知道会不会取消航班",
            "我想查杭州明天天气预报，若干小时后会下雨吗", "我只要周三杭州的天气", "周三查杭州天气",
            "杭州明天天气怎么样，我不知道要不要带伞", "我才知道杭州明天可能会下雨，帮我查一下天气"
    })
    void affirmativeRequestsOutsideTheGrammarKeepTheirOriginalWeatherRoute(String input) throws Exception {
        var script = script(input,F0,List.of(fixture(W,H,weather(false))),
                message(call("w",W,H)),message("杭州明天有小雨"));
        var baseline = new EvaluationRunner(BUILD,"offline","","","",new OkHttpClient(),ReadSettings.OFF).run(script);
        var result = runner.run(script);
        assertEquals(List.of(W),events(baseline,"source").stream().map(Event::name).toList(),input);
        assertEquals(trace(baseline),trace(result),input);
        assertEquals(baseline.reply(),result.reply(),input);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "特别提醒你别查杭州天气", "我不想知道杭州天气", "记住别查杭州明天的天气",
            "千万别把杭州明天的天气告诉我", "明天杭州天气千万别帮我查", "我特别不想查杭州明天的天气",
            "别忘了我说过不要查杭州天气", "主要是想说杭州明天的天气别查了", "请不要再给我查杭州明天天气"
    })
    void anExplicitRefusalStillWinsAfterAffirmativeWords(String input) throws Exception {
        var result = replay(input,List.of(fixture(W,H,weather(false))),message(call("w",W,H)),message("杭州小雨"));
        assertTrue(events(result,"source").isEmpty(),input);
        assertTrue(result.requestHashes().isEmpty(),input);
        assertTrue(result.reply().path("text").asText().contains("不查"),input);
    }

    @Test void deniedOrUnresolvedRequestsCannotFallThroughToWeather() throws Exception {
        var draft = message("已经查过了，杭州明天有小雨");
        var offer = message(call("w", W, H));
        var fixtures = List.of(fixture(W,H,weather(false)));
        for (String input : List.of("不用查杭州明天的天气", "明天不用查杭州天气了", "不要查杭州明天的天气",
                "明天杭州会不会下雨，先不要查",
                "取消杭州明天的天气查询", "不需要杭州的天气", "杭州天气别再播了", "杭州明天的天气不查了",
                "查杭州明天的天气，不用查杭州", "杭州明天会下雨吗？如果下雨，再查苏州天气",
                "请别再帮我查杭州天气", "如果明天是周四，再查杭州天气", "明天如果是周四才查杭州天气",
                "明天如果是工作日，再查杭州天气", "明天是工作日才查杭州天气", "明天是不是周四，若是就查杭州天气",
                "只要我同意再查杭州天气", "主要是想问明天要是周三再查杭州天气", "只有明天是工作日才查杭州天气", "只要是工作日就查杭州天气",
                "杭州明天要是下雨，天气会特别冷吗", "明天是工作日的话，查杭州天气",
                "明天星期几，如果是工作日，再查杭州那天会不会下雨", "明天星期几，如果是周三，再查杭州今天的天气")) {
            for (Object first : List.of(offer, draft)) {
                var result = replay(input, fixtures, first, draft);
                assertTrue(events(result,"source").isEmpty(),input);
                assertTrue(result.requestHashes().isEmpty(),input);
                var text = result.reply().path("text").asText();
                assertFalse(text.contains("小雨") || text.contains("已经查"), input);
                assertTrue(text.contains("不查") || text.contains("？"),input);
            }
        }
    }

    @Test void excludingWeatherPreservesOnlyTheExplicitDate() throws Exception {
        for (String input : List.of("今天几号，不用查天气", "不用查天气，今天几号", "今天几号，不用查杭州天气", "今天几号不用查天气",
                "明天星期几？不用查杭州天气", "明天星期几，别查天气了", "明天星期几别查杭州天气", "不用查天气明天星期几")) {
            boolean next = input.contains("明天");
            var args = Map.of("offsetDays",next ? 1 : 0);
            var date = fixture(D,args,Map.of("date",next ? "2026-12-16" : "2026-12-15",
                    "weekday",next ? "星期三" : "星期二","timezone","Asia/Shanghai","offsetDays",args.get("offsetDays")));
            var correct = message(call("d",D,args));
            var early = message(call("w",W,H));
            for (Object first : List.of(correct,early,message("杭州明天小雨，今天是1月1日"))) {
                var result = runner.run(script(input,F0,List.of(date,fixture(W,H,weather(false))),first,correct));
                assertEquals(first == early ? List.of("undeclared_or_disabled_tool") : List.of(),result.reasons(),input);
                assertEquals(List.of(D),events(result,"source").stream().map(Event::name).toList(),input);
                assertEquals(first == correct ? 1 : 2,result.requestHashes().size(),input);
                for (var event : events(result,"model")) assertEquals(JSON.valueToTree(List.of(D)),event.data().path("tools"));
                var text = result.reply().path("text").asText();
                assertTrue(text.contains(next ? "三" : "12月15日") && !text.contains("小雨") && !text.contains("天气"),text);
            }
        }
    }

    @Test void anExcludedTargetCannotSuppressOrReplaceTheRequestedCity() throws Exception {
        for (String input : List.of("不用查日期，只查杭州明天的天气", "不用查别的，查杭州明天的天气",
                "不要查苏州，只查杭州明天的天气", "别查上海天气了，查杭州明天的天气",
                "查杭州明天的天气，不用查苏州", "查杭州明天天气，别查明天星期几了",
                "不查苏州只查杭州明天的天气", "查杭州明天的天气不用查苏州")) {
            for (boolean wrongCity : List.of(false, true)) {
                var correct = message(call("h",W,H));
                var first = wrongCity ? message(call("s",W,S)) : correct;
                var result = replay(input,List.of(fixture(W,H,weather(false))),first,correct);
                assertEquals(List.of(W),events(result,"source").stream().map(Event::name).toList(),input);
                assertEquals(wrongCity ? 2 : 1,result.requestHashes().size(),input);
                for (var event : events(result,"model")) assertEquals(JSON.valueToTree(List.of(W)),event.data().path("tools"));
                var text = result.reply().path("text").asText();
                assertTrue(text.contains("杭州") && text.contains("小雨") && !text.contains("苏州"),input);
            }
        }
    }

    @Test void weatherDependentAdviceDoesNotConditionTheLookup() throws Exception {
        for (String input : List.of("查杭州明天天气，如果下雨提醒我带伞", "杭州明天天气怎么样，如果下雨我就带伞",
                "杭州明天会下雨吗？如果下雨，我要带伞吗？", "杭州明天会下雨吗，如果不下就去爬山",
                "杭州明天会下雨吗，如果下雨我就改计划", "杭州明天会下雨吗如果下雨我就改计划")) {
            var result = replay(input,List.of(fixture(W,H,weather(false))),message(call("w",W,H)));
            assertEquals(List.of(W),events(result,"source").stream().map(Event::name).toList(),input);
            var text = result.reply().path("text").asText();
            assertTrue(text.contains("杭州") && text.contains("小雨") && !text.contains("什么情况下"),input);
            if (input.contains("带伞")) assertTrue(text.contains("带伞") && !text.contains("已设置"),input);
        }
    }

    @Test void falseWeekdayRejectsPrematureWeatherAndUnsupportedDraft() throws Exception {
        var tomorrow = Map.of("offsetDays",1);
        var date = fixture(D,tomorrow,Map.of("date","2026-12-16","weekday","周三","timezone","Asia/Shanghai","offsetDays",1));
        for (boolean early : List.of(true,false)) {
            var first = early ? message(call("w",W,H)) : message("杭州明天小雨");
            var result = runner.run(script(IF.replace("周三","周四"), F0, List.of(date,fixture(W,H,weather(false))),
                    first, message(call("d", D, tomorrow))));
            assertEquals(early ? List.of("undeclared_or_disabled_tool") : List.of(),result.reasons());
            assertEquals(0,events(result,"lease").getFirst().data().path("active").asInt(-1));
            assertEquals(List.of(D), events(result,"source").stream().map(Event::name).toList());
            assertEquals(2,events(result,"model").size());
            for (var event : events(result,"model")) assertEquals(JSON.valueToTree(List.of(D)),event.data().path("tools"));
            var text = result.reply().path("text").asText();
            assertTrue(text.contains("三") && text.contains("未查天气") && !text.contains("小雨"), text);
        }
    }

    private static Object forecast(Map<String,String> args, int high) {
        return fixture(W,args,Map.of("city",args.get("city"),"today","2026-12-15",
                "forecasts",List.of(Map.of("date","2026-12-16","high",high,"unit","℃"))));
    }

    @Test void comparisonNeedsAnExplicitMetricBeforeAnyInference() throws Exception {
        for (String input : List.of("杭州和苏州明天哪个更热？","杭州、苏州明天哪个更热？","明天杭州和苏州哪个更热？",
                "杭州和苏州明天哪个城市更热？","明天苏州和杭州哪儿更热？","明天杭州和苏州哪边更热？")) {
            var missing = replay(input,List.of(),message("杭州更热"));
            assertTrue(missing.requestHashes().isEmpty(),input);
            assertTrue(events(missing,"source").isEmpty(),input);
            var text = missing.reply().path("text").asText();
            assertTrue(text.contains("最高温") && text.contains("？"),input);
            var high = replay(input+"按最高温比。",List.of(forecast(H,18),forecast(S,16)),
                    message(call("h",W,H)),message(call("s",W,S)));
            assertEquals(List.of(W,W),events(high,"source").stream().map(Event::name).toList(),input);
            assertTrue(high.reply().path("text").asText().contains("杭州高2℃"),input);
        }
    }
}
