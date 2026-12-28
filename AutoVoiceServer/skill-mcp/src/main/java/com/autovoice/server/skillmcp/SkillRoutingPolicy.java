package com.autovoice.server.skillmcp;

import static com.autovoice.server.contracts.skill.SkillRouter.*;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Deterministic first-stage business range selection for the Skill Platform.
 *
 * <p>Hard system protections (non-execution, exit, navigation, chat) always run first.
 * Active skills in the published manifest supply declarative {@link RoutingSpec} matchers;
 * built-in weather/datetime/news matchers remain the default fallback when a built-in range
 * has no custom routing rules. {@code car_control} keeps its system fallback unless an active
 * manifest explicitly publishes a {@code car_control} business skill.</p>
 */
public final class SkillRoutingPolicy {
    /** Compiled matcher for one active business skill range. */
    public record RouteMatcher(String range, String skillId, String skillName, RoutingSpec routing) {
        public RouteMatcher {
            range = normalizeRange(range);
            skillId = skillId == null ? "" : skillId;
            skillName = skillName == null ? "" : skillName;
            routing = routing == null ? RoutingSpec.EMPTY : routing;
        }
    }

    private static final Pattern NON_EXECUTION = Pattern.compile(
            "翻译|英文|英语|译文|translate|怎么念|怎么读|怎么说|什么意思|复述|改写|转述|解释一下");
    private static final Pattern QUOTED = Pattern.compile("[‘’“”\"'`「」『』][^‘’“”\"'`「」『』]{1,40}[‘’“”\"'`「」『』]");
    private static final Pattern NAVIGATION = Pattern.compile(
            "导航|规划路线|路线规划|怎么走|怎么去|开车去|带我去|(?:去|到)[^，。！？?]{0,12}(?:机场|航站楼|火车站|高铁站|地铁站)"
                    + "|(?:找|搜|查)[^，。！？?]{0,16}(?:附近的|周边|星巴克|充电站|咖啡|餐厅|酒店|大厦|博物馆)"
                    + "|找[^，。！？?]{0,10}(?:北京|上海|杭州|三亚|深圳|广州)");
    private static final Pattern CLIMATE_GUARD = Pattern.compile(
            "空调|温度调到|调到[0-9一二三四五六七八九十]+度");
    private static final Pattern CAR_CONTROL = Pattern.compile(
            "车窗|开窗|关窗|摇下|打开.*(?:灯|门)|关闭.*(?:灯|门)");
    private static final Pattern EXIT = Pattern.compile("结束(?:这次|当前)?(?:语音)?对话|退出(?:语音)?对话|结束对话");
    private static final Pattern CHAT = Pattern.compile("陪我聊|闲聊|聊会天|聊聊天|随便聊聊");

    private static final Pattern NEWS = Pattern.compile("新闻|简报|资讯|头条|播报");
    private static final Pattern WEATHER = Pattern.compile(
            "带伞|下雨|天气|气温|温度|最高温|最低温|(?:哪儿|哪里|哪个城市|哪边)(?:更|比较)?(?:暖和|冷|热)|多少度|多少摄氏度|预报|晴天|阴天|冷吗|热吗|穿什么|刮风");
    private static final Pattern WEATHER_QUESTION = Pattern.compile(
            "带伞|下雨|天气怎么样|天气如何|气温|温度|最高温|最低温|(?:哪儿|哪里|哪个城市|哪边)(?:更|比较)?(?:暖和|冷|热)|多少度|多少摄氏度|预报|晴天|阴天|冷吗|热吗|穿什么|刮风");
    private static final Pattern DATETIME = Pattern.compile(
            "几月几[号日]|几号|几号了|星期几|周几|礼拜几|什么日期|日期|现在几点|几点了|什么时间|几点钟");
    private static final Pattern FOLLOW_UP = Pattern.compile(
            "^(?:那|那么|还有|换成|改成|继续|然后)?[^，。！？?]{0,16}(?:呢|吗|怎么样)[？?。!！]*$|^(?:继续|还有呢|然后呢)[？?。!！]*$");
    private static final Pattern MULTI_JOIN = Pattern.compile("然后|接着|再|并且|同时|以及|还有|，|,|；|;");
    private static final Pattern NEWS_TOPIC_WEATHER = Pattern.compile(
            "新闻[^，。！？?]{0,8}(?:里|中|提到|报道|说)[^，。！？?]{0,8}天气|天气[^，。！？?]{0,6}预警");

    private static final List<RouteMatcher> BUILTIN_MATCHERS = List.of(
            new RouteMatcher(RANGE_WEATHER, "", "天气查询", RoutingSpec.EMPTY),
            new RouteMatcher(RANGE_DATETIME, "", "日期时间", RoutingSpec.EMPTY),
            new RouteMatcher(RANGE_NEWS, "", "新闻简报", RoutingSpec.EMPTY));

    private SkillRoutingPolicy() {}

    public static List<RouteMatcher> builtinMatchers() { return BUILTIN_MATCHERS; }

    public static boolean isHardSystemProtected(String phrase) {
        if (phrase == null || phrase.isBlank()) return false;
        String text = phrase.strip();
        return NON_EXECUTION.matcher(text).find() || EXIT.matcher(text).find();
    }

    public static List<RouteMatcher> fromManifest(List<RuntimeManifest.Skill> skills,
                                                  List<RuntimeManifest.SkillRoute> routes) {
        if (skills == null || routes == null || routes.isEmpty()) return List.of();
        Map<String, RuntimeManifest.Skill> byId = new LinkedHashMap<>();
        for (var s : skills) if (s != null) byId.put(s.id(), s);
        List<RouteMatcher> out = new ArrayList<>();
        for (var r : routes) {
            if (r == null) continue;
            String range = normalizeRange(r.range());
            if (!isBusinessRange(range)) continue;
            var skill = byId.get(r.skillId());
            if (skill == null || skill.revision() != r.skillRevision()) continue;
            out.add(new RouteMatcher(range, skill.id(), skill.name(), skill.effectiveRouting()));
        }
        return List.copyOf(out);
    }

    public static Decision route(String rawInput, Context context) {
        return route(rawInput, context, List.of());
    }

    public static Decision route(String rawInput, Context context, List<RouteMatcher> matchers) {
        Context ctx = context == null ? Context.EMPTY : context;
        String input = rawInput == null ? "" : rawInput.strip();
        Map<String, RouteMatcher> effective = effectiveMatchers(matchers);
        boolean configuredCarControl = matchers != null && matchers.stream()
                .anyMatch(m -> m != null && "car_control".equals(m.range()));

        String explicitRange = normalizeRange(ctx.explicitRange());
        if (RANGE_CHAT.equals(explicitRange)) return Decision.chat("explicit_chat");
        if (!explicitRange.isEmpty() && effective.containsKey(explicitRange)) {
            return decision(ctx, explicitRange, "explicit_skill");
        }
        if (ctx.chatEvent()) return Decision.chat("chat_session_event");
        if (input.isEmpty()) return Decision.none("empty");
        if (NON_EXECUTION.matcher(input).find() || hasQuotedInstruction(input)) {
            return Decision.none("non_execution");
        }
        if (EXIT.matcher(input).find()) return Decision.system("exit_dialogue");
        if (ctx.navigationRequested() || NAVIGATION.matcher(input).find()) return Decision.system("navigation");
        if (CLIMATE_GUARD.matcher(input).find()) return Decision.system("car_control");
        if (!configuredCarControl && CAR_CONTROL.matcher(input).find()) return Decision.system("car_control");
        if (CHAT.matcher(input).find()) return Decision.chat("chat_request");

        Set<String> targets = new LinkedHashSet<>();
        for (String clause : splitClauses(input)) {
            classifyClause(clause, effective, targets);
        }
        if (targets.size() > 1) return Decision.clarify(List.copyOf(targets), "multiple_business_targets");
        if (targets.size() == 1) {
            String range = targets.iterator().next();
            if (available(ctx, range)) return decision(ctx, range, "explicit_target");
            return Decision.clarify(List.of(range), "range_unavailable");
        }
        // Follow-up inheritance is only valid for the same conversation, an unexpired server-side
        // context and a known business target whose routing allows follow-ups.
        String previous = normalizeRange(ctx.previousRange());
        RouteMatcher prevMatcher = effective.get(previous);
        if (prevMatcher != null && prevMatcher.routing().allowFollowUp()
                && !excluded(input, prevMatcher.routing()) && inheritAllowed(input, ctx)) {
            if (available(ctx, previous)) return decision(ctx, previous, "follow_up");
            return Decision.clarify(List.of(previous), "range_unavailable");
        }
        return Decision.none("no_match");
    }

    private static Map<String, RouteMatcher> effectiveMatchers(List<RouteMatcher> custom) {
        Map<String, RouteMatcher> map = new LinkedHashMap<>();
        for (var b : BUILTIN_MATCHERS) map.put(b.range(), b);
        if (custom != null) {
            for (var m : custom) {
                if (m != null && isBusinessRange(m.range())) {
                    map.put(m.range(), m);
                }
            }
        }
        return map;
    }

    private static Decision decision(Context ctx, String range, String reason) {
        String skill = ctx.explicitSkillId();
        return Decision.business(range, skill, reason);
    }

    private static boolean available(Context ctx, String range) {
        return ctx.availableRanges().isEmpty() || ctx.availableRanges().contains(range);
    }

    private static void classifyClause(String clause, Map<String, RouteMatcher> effective, Set<String> targets) {
        boolean builtinNews = useBuiltin(clause, effective.get(RANGE_NEWS).routing());
        boolean builtinDatetime = useBuiltin(clause, effective.get(RANGE_DATETIME).routing());
        boolean builtinWeather = useBuiltin(clause, effective.get(RANGE_WEATHER).routing());
        String builtinHit = classifyBuiltinClause(clause, builtinNews, builtinDatetime, builtinWeather);
        if (builtinHit != null) targets.add(builtinHit);

        for (var matcher : effective.values()) {
            if (matchesRouting(clause, matcher.routing())) {
                targets.add(matcher.range());
            }
        }
    }

    // Only for a complete comparison parsed by the managed read pilot. Keep legacy routing unchanged.
    static boolean allowsBuiltinComparison(String input, String normalized, Context ctx, List<RouteMatcher> matchers) {
        var weather = effectiveMatchers(matchers).get(RANGE_WEATHER).routing();
        return available(ctx, RANGE_WEATHER) && useBuiltin(input, weather) && !excluded(normalized, weather);
    }

    static boolean mentionsWeather(String text) {
        return WEATHER.matcher(text).find();
    }

    private static boolean useBuiltin(String clause, RoutingSpec routing) {
        return routing.keywords().isEmpty() && !excluded(clause, routing);
    }

    private static boolean excluded(String text, RoutingSpec routing) {
        if (routing.excludeKeywords().isEmpty()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        return routing.excludeKeywords().stream().anyMatch(term -> lower.contains(term.toLowerCase(Locale.ROOT)));
    }

    private static boolean matchesRouting(String clause, RoutingSpec routing) {
        if (routing.keywords().isEmpty() || excluded(clause, routing)) return false;
        String lower = clause.toLowerCase(Locale.ROOT);
        for (String keyword : routing.keywords()) {
            if (!keyword.isEmpty() && lower.contains(keyword.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    private static String classifyBuiltinClause(String clause, boolean checkNews, boolean checkDatetime,
                                                boolean checkWeather) {
        boolean news = checkNews && NEWS.matcher(clause).find();
        boolean datetime = checkDatetime && DATETIME.matcher(clause).find();
        boolean weather = checkWeather && WEATHER.matcher(clause).find();
        if (news && (NEWS_TOPIC_WEATHER.matcher(clause).find()
                || !WEATHER_QUESTION.matcher(clause).find())) {
            weather = false;
        }
        if (news && clause.matches(".*(?:天气|气温|温度|下雨).*(?:新闻).*")
                && !clause.matches(".*(?:查|看|问).*(?:天气|气温|温度|下雨).*")) {
            weather = false;
        }
        if (clause.matches(".*新闻.*(?:吗|？|\\?).*") && weather
                && !clause.matches(".*(?:带伞|查天气|天气怎么样|会下雨|气温|多少度).*")) {
            weather = false;
        }
        if (news && weather && clause.matches(".*(?:查|看|问)[^，。]{0,6}天气.*")) {
            // The same clause asks for both only when it truly contains an execution request.
            return null;
        }
        if ((int) (news ? 1 : 0) + (weather ? 1 : 0) + (datetime ? 1 : 0) > 1) {
            if (datetime && !weather && !news) return RANGE_DATETIME;
            if (news && !weather && !datetime) return RANGE_NEWS;
            if (weather && !news && !datetime) return RANGE_WEATHER;
            return null;
        }
        if (news) return RANGE_NEWS;
        if (datetime) return RANGE_DATETIME;
        if (weather) return RANGE_WEATHER;
        return null;
    }

    private static List<String> splitClauses(String input) {
        List<String> clauses = new ArrayList<>();
        for (String part : MULTI_JOIN.split(input)) {
            if (!part.isBlank()) clauses.add(part);
        }
        if (clauses.isEmpty()) clauses.add(input);
        return clauses;
    }

    private static boolean hasQuotedInstruction(String input) {
        var matcher = QUOTED.matcher(input);
        while (matcher.find()) {
            String inner = matcher.group();
            if (NOW_TOOL_ACTION.matcher(inner).find()) return true;
        }
        return false;
    }
    private static final Pattern NOW_TOOL_ACTION = Pattern.compile(
            "天气|新闻|车窗|导航|日期|星期|几号|带伞|搜索|查询|打开|关闭");

    private static boolean inheritAllowed(String input, Context ctx) {
        if (!ctx.contextValid() || ctx.conversationId() == null || ctx.conversationId().isBlank()
                || !ctx.conversationId().equals(ctx.previousConversationId())) return false;
        if (ctx.previousInput() == null || ctx.previousInput().isBlank()) return false;
        return FOLLOW_UP.matcher(input).find();
    }
}
