package com.autovoice.server.navigation;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** An interpretation of a read request. Purpose is never permission to launch a map. */
public record NavigationQuery(Purpose purpose, List<StopQuery> stops, Set<Routing> preferences,
                              Set<Routing> requirements) {
    public enum Purpose { SEARCH, PREVIEW, NAVIGATE }
    public enum Routing { AVOID_HIGHWAYS, PREFER_HIGHWAYS, AVOID_CONGESTION, LESS_TOLLS, FASTEST }
    private static final Pattern PREVIEW = Pattern.compile("只看|看看|预览|比较路线|怎么走|多远|多久|路线有几");
    private static final Pattern MOTION = Pattern.compile("^(?:请|帮我|麻烦|我要|我想|带我|开车|先|现在|直接|开始)*+(?:导航|去|回家|回公司|带我去)");
    private static final Pattern NEXT_STOP = Pattern.compile("(?:再|然后|接着|最后)(?:去|到|回|前往)");
    private static final Pattern DESTINATION_FIRST = Pattern.compile(
            "^(?:请|帮我|麻烦|我要|我想|带我|开车|现在|直接|开始)*+(?:导航(?:去|到|至|回)?|去|回)"
            + "([^，,。！？]{1,256}?)[，,]?(?:路上|中途|途中|顺路|顺便)?(?:先去|先到|先回|途[经径]|经过|路过|顺路去|顺便去)(.+)$");
    private static final Pattern NEGATION = Pattern.compile("不要(?:去|导航)|别(?:去|导航)|不用导航|翻译|是什么意思");

    private static final Pattern REFINE_PREFIX = Pattern.compile(
            "^(?:请)?(?:帮我)?(?:导航到|导航去|导航至|带我去|我要去|去)[，,：:]*");
    private static final Pattern REFINE_CONFLICT = Pattern.compile("[？?]|(?:别走|不走|不要走|避开)高速");
    private static final Pattern END_MARKS = Pattern.compile("[。.!！]+$");

    /** Older clients send the entire utterance when asked to replace a missing stop. */
    public static String refinementName(String transcript) {
        String text = END_MARKS.matcher(transcript.strip()).replaceFirst("").strip();
        String name = REFINE_PREFIX.matcher(text).replaceFirst("").strip();
        if (name.isEmpty() || name.length() > 256 || name.equals("导航") || NEGATION.matcher(text).find()
                || PREVIEW.matcher(text).find() || NEXT_STOP.matcher(text).find()
                || DESTINATION_FIRST.matcher(text).matches() || REFINE_PREFIX.matcher(name).find()
                || REFINE_CONFLICT.matcher(text).find())
            throw new IllegalArgumentException("请明确一个地点。");
        return name;
    }

    /** Distinct filters on the same name must never share results. */
    public record StopQuery(String name, String filterKey) {
        public StopQuery {
            name = name.strip();
            if (name.isEmpty() || name.length() > 256 || filterKey == null)
                throw new IllegalArgumentException("invalid stop");
        }
    }

    public NavigationQuery {
        stops = List.copyOf(stops);
        preferences = Set.copyOf(preferences);
        requirements = Set.copyOf(requirements);
        if (purpose == null || stops.isEmpty() || stops.size() > 5)
            throw new IllegalArgumentException("请提供一到五个地点。");
        if ((requirements.contains(Routing.AVOID_HIGHWAYS) || preferences.contains(Routing.AVOID_HIGHWAYS))
                && preferences.contains(Routing.PREFER_HIGHWAYS))
            throw new IllegalArgumentException("请确认是否走高速。");
    }

    public static NavigationQuery normalize(String transcript, List<String> destinations, String modelPreference) {
        var stops = destinations.stream().map(name -> new StopQuery(name, "")).toList();
        return interpret(transcript, stops, modelPreference);
    }

    public static NavigationQuery interpret(String transcript, List<StopQuery> stops, String modelPreference) {
        String text = transcript == null ? "" : transcript.replaceAll("\\s+", "");
        Purpose purpose = NEGATION.matcher(text).find() ? Purpose.SEARCH
                : PREVIEW.matcher(text).find() ? Purpose.PREVIEW
                : MOTION.matcher(text).find() ? Purpose.NAVIGATE : Purpose.SEARCH;
        var soft = EnumSet.noneOf(Routing.class);
        var hard = EnumSet.noneOf(Routing.class);
        var first = DESTINATION_FIRST.matcher(text);
        if (first.matches()) {
            // “导航回家，先去超市” describes the destination before the actual visits.
            // Only rotate an explicit matching destination. Never sort arbitrary model output.
            String target = first.group(1);
            var visits = new ArrayList<>(stops);
            if (visits.size() < 2) throw new IllegalArgumentException("请补充途经点和终点。");
            if (!sameDestination(target, visits.getLast())) {
                if (!sameDestination(target, visits.getFirst()))
                    throw new IllegalArgumentException("请明确最后的目的地。");
                visits.add(visits.removeFirst());
            }
            verifyOrder(first.group(2), visits.subList(0, visits.size() - 1));
            if (visits.size() == 2 && !first.group(2).contains(spokenName(visits.getFirst())))
                throw new IllegalArgumentException("请明确途经点。");
            stops = visits;
        } else {
            verifyOrder(text, stops);
        }
        if (text.contains("别走高速") || text.contains("不走高速") || text.contains("不要走高速") || text.contains("避开高速")) {
            hard.add(Routing.AVOID_HIGHWAYS);
        } else if (text.contains("少走高速")) soft.add(Routing.AVOID_HIGHWAYS);
        if (text.contains("高速优先") || text.contains("优先走高速")) soft.add(Routing.PREFER_HIGHWAYS);
        if (text.contains("少收费") || text.contains("避免收费")) soft.add(Routing.LESS_TOLLS);
        if (text.contains("躲避拥堵") || text.contains("避开拥堵")) soft.add(Routing.AVOID_CONGESTION);
        if (text.contains("最快路线") || text.contains("路线最快")) soft.add(Routing.FASTEST);
        if (hard.isEmpty() && soft.isEmpty() && modelPreference != null && !"DEFAULT".equals(modelPreference)) {
            soft.add(Routing.valueOf(modelPreference));
        }
        return new NavigationQuery(purpose, stops, soft, hard);
    }

    private static String spokenName(StopQuery stop) {
        String name = stop.name().replaceAll("\\s+", "");
        String saved = NavigationQueries.savedRef(name);
        return saved == null ? name : saved.equals("home") ? "家" : "公司";
    }

    private static boolean sameDestination(String target, StopQuery stop) {
        return spokenName(new StopQuery(target, "")).equals(spokenName(stop));
    }

    private static void verifyOrder(String text, List<StopQuery> stops) {
        long links = NEXT_STOP.matcher(text).results().count();
        if (links == 0 && stops.size() <= 1) return;
        if (links >= stops.size()) throw new IllegalArgumentException("请确认是否遗漏了途经点。");
        int cursor = 0;
        for (var stop : stops) {
            String name = spokenName(stop);
            int at = text.indexOf(name, cursor);
            if (at < 0) throw new IllegalArgumentException("请确认途经点和目的地的顺序。");
            cursor = at + name.length();
        }
    }

    public NavigationQuery replace(int index, String name) {
        var next = new ArrayList<>(stops);
        next.set(index, new StopQuery(name, stops.get(index).filterKey()));
        return new NavigationQuery(purpose, next, preferences, requirements);
    }
}
