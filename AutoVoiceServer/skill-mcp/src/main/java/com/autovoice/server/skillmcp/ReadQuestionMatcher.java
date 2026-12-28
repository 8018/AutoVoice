package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.skill.SkillRouter;
import java.time.DayOfWeek;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Whole utterances only. Unknown names and unconsumed text retain ordinary routing. */
final class ReadQuestionMatcher {
    private static final String CITY = "(?:杭州|苏州|北京|上海|广州|深圳|南京|成都|重庆|武汉|西安|天津|宁波|无锡|长沙|三亚)";
    private static final String DAY = "(?:今天|明天|后天|那天)";
    private static final String ASK = "(?:请)?(?:帮我)?(?:查一下|查询|查|看看)?";
    private static final Pattern WEATHER = Pattern.compile(ASK + "(" + DAY + ")?(?:(" + CITY + ")市?)?(" + DAY
            + ")?的?(?:天气(?:怎么样|如何|预报)?|(?:会不会|会)?下雨吗?)");
    private static final Pattern COMPARE = Pattern.compile(ASK + "(今天|明天|后天)?(" + CITY + ")(?:和|、|跟|与)(" + CITY
            + ")(今天|明天|后天)?(?:哪儿|哪里|哪个城市|哪个|哪边)(?:更|比较)?(?:热|暖和)[，,？?。]?(按最高温(?:度)?比(?:较)?)?");
    private static final Pattern DATE = Pattern.compile("(" + ASK + "(今天|明天|后天)(?:是)?(几号|几月几号|星期几|周几|礼拜几))[，,？?。；;]?");
    private static final Pattern IF = Pattern.compile("(?:如果|要是)(?:是)?(?:周|星期)([一二三四五六日天])[，,]?(?:再|才|就)");

    // OMIT consumes a whole clause. In free text 别 and 要是 also occur inside words
    // (分别、特别、主要是), so require a clause boundary, speaker cue or topic before them.
    private static final String TOPIC = "(?:天气|预报|气温|温度|降雨|下雨)";
    private static final String LEAD = "(?:^|[，,。！？!?；;你您我请先也就都再可]|还是|现在|暂时|千万|麻烦|记得|记住|最好|一定"
            + "|" + DAY + "|" + CITY + "市?|" + TOPIC + ")";
    private static final String REFUSAL = "(?:(?<![要用需想准许])不(?:用|要|必|需要|想|准|许)|无需|禁止|取消|停止)";
    private static final String MODIFIERS = "(?:再|去|给我|帮我|替我|继续|帮忙){0,4}";
    private static final String ACTION = "(?:查|看|搜|问|报|播|告诉我)";
    // A refusal must govern a lookup or its target directly. Do not skip over other
    // predicates (别忘了查、不要担心), or negate the second half of 查不查 / 要不要查.
    private static final Pattern NEGATED = Pattern.compile(
            "(?:" + REFUSAL + "|" + LEAD + "别)" + MODIFIERS + "(?:" + ACTION
                    + "|知道|了解|把?" + DAY + "?(?:" + CITY + "市?)?" + DAY + "?的?" + TOPIC + ")"
                    + "|(?<![查看搜问报播])不" + MODIFIERS + ACTION
                    + "|(?:天气|预报)(?:先)?(?:不用了|算了|不要了|取消了)");
    private static final String CALENDAR = "(?:工作日|休息日|节假日|周末|(?:周|星期|礼拜)[一二三四五六日天])";
    private static final Pattern CONDITIONAL = Pattern.compile(
            "如果|假如|倘若|除非|否则|" + LEAD + "(?:要是|若(?!干))"
                    + "|(?:只要|只有)(?:" + DAY + "?是" + CALENDAR
                    + "|[^，,。！？?；;]{1,24}[，,]?(?:才|再|就)" + MODIFIERS + ACTION + ")"
                    + "|" + CALENDAR + "[，,？?。]?(?:才|再|就)"
                    + "|的话[，,？?。]?(?:才|再|就|请|帮我|" + ACTION + ")"
                    + "|(?<!刚)才" + MODIFIERS + ACTION);

    private static final Pattern OMIT = Pattern.compile("(?:请)?(?:先)?(?:" + REFUSAL + "|别|不(?=查))"
            + "(?:再|帮我)?(?:查一下|查询|查|看)?(?:别的|其他的?|(?:今天|明天|后天)?(?:日期|星期几|周几|几号)"
            + "|(?:" + DAY + ")?(" + CITY + ")市?(?:" + DAY + ")?(?:的?天气(?:预报)?)?)了?");
    private static final Pattern OMIT_WEATHER = Pattern.compile("(?:请)?(?:先)?(?:" + REFUSAL + "|别|不(?=查))"
            + "(?:再|帮我)?(?:查一下|查询|查|看)?(?:" + DAY + ")?(?:" + CITY + "市?)?(?:" + DAY
            + ")?的?(?:天气(?:预报)?|(?:会不会|会)?下雨)了?");

    static Optional<Questions> dateWithoutWeather(String input, SkillRouter.Context ctx,
            List<SkillRoutingPolicy.RouteMatcher> routes, SkillRouter.Decision decision) {
        if (input == null || input.length() > 128 || ctx.navigationRequested() || ctx.chatEvent()
                || present(ctx.explicitRange()) || present(ctx.explicitSkillId())
                || !(dateAndWeather(decision) || "no_match".equals(decision.reason()) || explicit(decision,"datetime")))
            return Optional.empty();
        String text = input.replaceAll("[ 　]", "").replaceFirst("[？?。！!]$", "");
        var omitted = OMIT_WEATHER.matcher(text);
        var date = DATE.matcher(text);
        if (omitted.lookingAt()) {
            date = DATE.matcher(text.substring(omitted.end()).replaceFirst("^[，,？?。；;]", ""));
            if (!date.matches()) return Optional.empty();
        } else if (!date.lookingAt() || !OMIT_WEATHER.matcher(text.substring(date.end())).matches()) {
            return Optional.empty();
        }
        if (!explicit(SkillRoutingPolicy.route(date.group(1),ctx,routes),"datetime")) return Optional.empty();
        return Optional.of(new Questions(days(date.group(2)), !date.group(3).endsWith("号"), -1, List.of(), false, null));
    }

    private static final Pattern RAIN_RESULT = Pattern.compile(
            "(?:如果|假如|要是|若)(?:不?下雨?|有雨|没雨)(?:的话)?[，,]?(.{1,32})");
    private static final Pattern OTHER_REQUEST = Pattern.compile(CITY + "|" + DAY
            + "|查|搜|看|问|天气|预报|星期|周[一二三四五六日天]|工作日|取消|停止|不用|不要查|别|算了|导航|播放|打开|关闭|设置|预约|帮我|安排");
    private static final Pattern HYPOTHETICAL = Pattern.compile(
            "(?:如果|假如|要是|若)(?:" + DAY + ")?(?:" + CITY + "市?)?(?:" + DAY + ")?下雨(?:的话)?[，,]?(?:我)?(?:需要|要不要|要|该)?带雨?伞吗?[？?。]?");

    static boolean dateAndWeather(SkillRouter.Decision decision) {
        return "multiple_business_targets".equals(decision.reason())
                && Set.copyOf(decision.candidates()).equals(Set.of("weather", "datetime"));
    }

    private static boolean weatherConsequence(String clause) {
        var result = RAIN_RESULT.matcher(clause);
        if (!result.matches() || OTHER_REQUEST.matcher(result.group(1)).find()) return false;
        String action = result.group(1);
        return action.matches("(?:我|提醒我)?(?:就|需要|要不要|要|该)?带雨?伞吗?")
                || action.matches("我?(?:就|会|打算|准备)[^，,。？?；;]+");
    }

    // For unpunctuated speech split only at the end of a fully parsed first target.
    private static String[] clauses(String text) {
        var first = OMIT.matcher(text);
        if (!first.lookingAt()) first = WEATHER.matcher(text);
        if (!first.lookingAt() || first.end() == text.length()) return new String[0];
        return new String[]{first.group(), text.substring(first.end()).replaceFirst("^[，,？?。；;]", "")};
    }

    // Consume both clauses. Only the affirmative fragment can supply a city, day or permission.
    static Optional<Questions> scopedWeather(String input, SkillRouter.Context ctx,
            List<SkillRoutingPolicy.RouteMatcher> routes, SkillRouter.Decision decision) {
        if (input == null || input.length() > 128 || !(explicit(decision, "weather") || dateAndWeather(decision)))
            return Optional.empty();
        String[] parts = clauses(input.replaceAll("[ 　]", "").replaceFirst("[？?。！!]$", ""));
        if (parts.length != 2) return Optional.empty();
        boolean consequence = weatherConsequence(parts[1]);
        boolean firstOmitted = !consequence && OMIT.matcher(parts[0]).matches();
        var omitted = OMIT.matcher(parts[firstOmitted ? 0 : 1]);
        if (!consequence && !omitted.matches()) return Optional.empty();
        String city = consequence ? null : omitted.group(1);
        String positive = parts[firstOmitted ? 1 : 0];
        if (!explicit(SkillRoutingPolicy.route(positive, ctx, routes), "weather")) return Optional.empty();
        return match(positive.replaceFirst("^只(?=查|看)", ""), ctx, routes)
                .filter(q -> q.dateOffset() < 0 && q.cities().size() == 1 && !q.cities().getFirst().equals(city))
                .map(q -> consequence && parts[1].contains("伞") ? q.withUmbrellaAdvice() : q);
    }

    // A restriction can only remove authority. It must never be used as evidence for a query.
    static String restriction(String input, SkillRouter.Context ctx, SkillRouter.Decision decision, ReadPolicy policy) {
        if (input == null || policy.observe() || ctx.navigationRequested() || ctx.chatEvent()
                || present(ctx.explicitRange()) || present(ctx.explicitSkillId())) return null;
        String text = input.replaceAll("[\\s　]", "");
        boolean weather = switch (decision.reason()) {
            case "multiple_business_targets" -> dateAndWeather(decision);
            case "no_match" -> SkillRoutingPolicy.mentionsWeather(text);
            default -> decision.business() && "weather".equals(decision.range());
        };
        if (!weather) return null;
        if (NEGATED.matcher(text).find()) return "好的，不查天气。";
        if (policy.weekdayCondition() && CONDITIONAL.matcher(text).find() && !HYPOTHETICAL.matcher(text).matches())
            return "暂时无法确认这个条件，您想在什么情况下查天气？";
        return null;
    }

    static Optional<Questions> match(String input, SkillRouter.Context ctx) {
        return match(input, ctx, List.of());
    }

    static Optional<Questions> match(String input, SkillRouter.Context ctx, List<SkillRoutingPolicy.RouteMatcher> routes) {
        if (input == null || input.length() > 128 || ctx.navigationRequested() || ctx.chatEvent()
                || present(ctx.explicitRange()) || present(ctx.explicitSkillId())) return Optional.empty();
        String text = input.replaceAll("[ 　]", "").replaceFirst("[？?。！!]$", "");
        var date = DATE.matcher(text);
        int offset = -1;
        boolean weekday = false;
        DayOfWeek condition = null;
        if (date.lookingAt()) {
            if (!explicit(SkillRoutingPolicy.route(date.group(1), ctx, routes), "datetime")) return Optional.empty();
            offset = days(date.group(2));
            weekday = !date.group(3).endsWith("号");
            text = text.substring(date.end());
            var when = IF.matcher(text);
            if (when.lookingAt()) {
                if (!weekday) return Optional.empty();
                condition = DayOfWeek.of(1 + "一二三四五六日".indexOf(when.group(1).replace('天', '日')));
                text = text.substring(when.end());
            }
        }
        var route = SkillRoutingPolicy.route(text, ctx, routes);
        var comparison = COMPARE.matcher(text);
        if (offset < 0 && comparison.matches()) {
            if (!explicit(route, "weather") && !("no_match".equals(route.reason())
                    && SkillRoutingPolicy.allowsBuiltinComparison(input, text, ctx, routes))) return Optional.empty();
            if (comparison.group(2).equals(comparison.group(3)) || comparison.group(1) != null && comparison.group(4) != null)
                return Optional.empty();
            String target = comparison.group(1) != null ? comparison.group(1) : comparison.group(4);
            return Optional.of(new Questions(-1, false, days(target), List.of(comparison.group(2), comparison.group(3)),
                    comparison.group(5) != null, null));
        }
        if (!explicit(route, "weather")) return Optional.empty();
        var w = WEATHER.matcher(text);
        if (!w.matches() || w.group(1) != null && w.group(3) != null) return Optional.empty();
        String day = w.group(1) != null ? w.group(1) : w.group(3);
        if ("那天".equals(day) && offset < 0) return Optional.empty();
        int target = day == null && offset >= 0 || "那天".equals(day) ? offset : days(day);
        if (condition != null && target != offset) return Optional.empty();
        return Optional.of(new Questions(offset, weekday, target,
                w.group(2) == null ? List.of() : List.of(w.group(2)), false, condition));
    }

    static boolean cityOnly(String text) {
        return text != null && text.length() < 12 && text.strip().matches(CITY + "市?[。？?]?");
    }

    private static boolean present(String s) { return s != null && !s.isBlank(); }
    private static int days(String s) { return "明天".equals(s) ? 1 : "后天".equals(s) ? 2 : 0; }
    private static boolean explicit(SkillRouter.Decision d, String range) {
        return d.business() && "explicit_target".equals(d.reason()) && range.equals(d.range());
    }
}
