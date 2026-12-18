package com.autovoice.server.contracts;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Deterministic first-stage business range selection for the Skill Platform pilot.
 *
 * <p>It deliberately does not infer authorization from free text or tool names: the selected
 * range is owned by the server and only a supported range can activate a configured skill.
 * Navigation, car control and explicit chat sessions keep their existing dedicated paths.</p>
 */
public final class SkillRouter {
    public static final String RANGE_WEATHER = "weather";
    public static final String RANGE_DATETIME = "datetime";
    public static final String RANGE_NEWS = "news";
    public static final String RANGE_CHAT = "chat";
    public static final String RANGE_NONE = "none";
    public static final List<String> BUSINESS_RANGES = List.of(RANGE_WEATHER, RANGE_DATETIME, RANGE_NEWS);
    public static final List<String> SUPPORTED_RANGES = List.of(RANGE_WEATHER, RANGE_DATETIME, RANGE_NEWS, RANGE_CHAT);

    public enum Kind { SYSTEM, BUSINESS, CLARIFY, CHAT, NONE }

    /**
     * Server-side context available for one user utterance. A follow-up may only inherit a
     * target inside the same conversation while its saved context is still valid.
     */
    public record Context(String conversationId, String previousConversationId, String previousRange,
                          boolean contextValid, String previousInput, boolean navigationRequested,
                          boolean chatEvent, String explicitRange, String explicitSkillId,
                          List<String> availableRanges) {
        public Context {
            availableRanges = availableRanges == null ? List.of() : List.copyOf(availableRanges);
        }

        public static final Context EMPTY = new Context("", "", "", false, "", false, false, null, null, List.of());

        public static Context followUp(String conversationId, String previousRange, String previousInput) {
            return new Context(conversationId, conversationId, previousRange, true, previousInput,
                    false, false, null, null, List.of());
        }
    }

    public record Decision(Kind kind, String range, String skillId, String reason, List<String> candidates) {
        public Decision {
            range = range == null ? RANGE_NONE : range;
            candidates = candidates == null ? List.of() : List.copyOf(candidates);
        }
        public boolean business() { return kind == Kind.BUSINESS; }
        public static Decision system(String reason) { return new Decision(Kind.SYSTEM, RANGE_NONE, null, reason, List.of()); }
        public static Decision none(String reason) { return new Decision(Kind.NONE, RANGE_NONE, null, reason, List.of()); }
        public static Decision chat(String reason) { return new Decision(Kind.CHAT, RANGE_CHAT, null, reason, List.of()); }
        public static Decision clarify(List<String> candidates, String reason) {
            return new Decision(Kind.CLARIFY, RANGE_NONE, null, reason, candidates);
        }
        public static Decision business(String range, String skillId, String reason) {
            return new Decision(Kind.BUSINESS, range, skillId, reason, List.of());
        }
    }

    private static final Pattern NON_EXECUTION = Pattern.compile(
            "翻译|英文|英语|译文|translate|怎么念|怎么读|怎么说|什么意思|复述|改写|转述|解释一下");
    private static final Pattern QUOTED = Pattern.compile("[‘’“”\"'`「」『』][^‘’“”\"'`「」『』]{1,40}[‘’“”\"'`「」『』]");
    private static final Pattern NAVIGATION = Pattern.compile(
            "导航|规划路线|路线规划|怎么走|怎么去|开车去|带我去|(?:去|到)[^，。！？?]{0,12}(?:机场|航站楼|火车站|高铁站|地铁站)"
                    + "|(?:找|搜|查)[^，。！？?]{0,16}(?:附近的|周边|星巴克|充电站|咖啡|餐厅|酒店|大厦|博物馆)"
                    + "|找[^，。！？?]{0,10}(?:北京|上海|杭州|三亚|深圳|广州)");
    private static final Pattern CAR_CONTROL = Pattern.compile(
            "车窗|开窗|关窗|摇下|空调|温度调到|调到[0-9一二三四五六七八九十]+度|打开.*(?:灯|门)|关闭.*(?:灯|门)");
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

    private SkillRouter() {}

    public static Decision route(String rawInput, Context context) {
        Context ctx = context == null ? Context.EMPTY : context;
        String input = rawInput == null ? "" : rawInput.strip();
        String explicitRange = normalizeRange(ctx.explicitRange());
        if (RANGE_CHAT.equals(explicitRange)) return Decision.chat("explicit_chat");
        if (!explicitRange.isEmpty() && BUSINESS_RANGES.contains(explicitRange)) {
            return decision(ctx, explicitRange, "explicit_skill");
        }
        if (ctx.chatEvent()) return Decision.chat("chat_session_event");
        if (input.isEmpty()) return Decision.none("empty");
        if (NON_EXECUTION.matcher(input).find() || hasQuotedInstruction(input)) {
            return Decision.none("non_execution");
        }
        if (EXIT.matcher(input).find()) return Decision.system("exit_dialogue");
        if (ctx.navigationRequested() || NAVIGATION.matcher(input).find()) return Decision.system("navigation");
        if (CAR_CONTROL.matcher(input).find()) return Decision.system("car_control");
        if (CHAT.matcher(input).find()) return Decision.chat("chat_request");

        Set<String> targets = new LinkedHashSet<>();
        for (String clause : splitClauses(input)) {
            String target = classifyClause(clause);
            if (target != null) targets.add(target);
        }
        if (targets.size() > 1) return Decision.clarify(List.copyOf(targets), "multiple_business_targets");
        if (targets.size() == 1) {
            String range = targets.iterator().next();
            if (available(ctx, range)) return decision(ctx, range, "explicit_target");
            return Decision.clarify(List.of(range), "range_unavailable");
        }
        // Follow-up inheritance is only valid for the same conversation, an unexpired server-side
        // context and a previous business target. A new explicit target was handled above.
        String previous = normalizeRange(ctx.previousRange());
        if (BUSINESS_RANGES.contains(previous) && inheritAllowed(input, ctx)) {
            if (available(ctx, previous)) return decision(ctx, previous, "follow_up");
            return Decision.clarify(List.of(previous), "range_unavailable");
        }
        return Decision.none("no_match");
    }

    private static Decision decision(Context ctx, String range, String reason) {
        String skill = ctx.explicitSkillId();
        return Decision.business(range, skill, reason);
    }

    private static boolean available(Context ctx, String range) {
        return ctx.availableRanges().isEmpty() || ctx.availableRanges().contains(range);
    }

    private static String classifyClause(String clause) {
        boolean news = NEWS.matcher(clause).find();
        boolean datetime = DATETIME.matcher(clause).find();
        boolean weather = WEATHER.matcher(clause).find();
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
            // Prefer datetime when a date question mentions weather only as a topic, otherwise
            // require clarification by returning no single target for this clause.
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

    public static String normalizeRange(String value) {
        if (value == null) return "";
        String normalized = value.strip().toLowerCase();
        return SUPPORTED_RANGES.contains(normalized) ? normalized : "";
    }

    public static boolean isSupportedRange(String value) {
        return SUPPORTED_RANGES.contains(normalizeRange(value));
    }
}
