package com.autovoice.server.app;

import com.autovoice.server.businesscatalog.BusinessTurn;
import com.autovoice.server.contracts.SessionContext;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.regex.Pattern;

/** Extract only the requested stop. The device owns anchor resolution and acceptance. */
final class NavigationEditParser {
    private NavigationEditParser() {}

    private static final Pattern EDIT_PLACE = Pattern.compile(
            "^(?:请|再|中途|沿途|顺路|路上|帮我|给我)*+(?:添加|加一个|加个|加一站|加上|增加|新增|途经|先去一下|去趟)"
            + "|换成|改成|改为|插入|顺路去|顺便去|中途去");
    // The device resolves the anchor against the remaining stops. A bare “后去” can describe time.
    private static final Pattern INSERT_AFTER = Pattern.compile(
            "^(?!翻译|他说|她说)(?!.*(?:早饭|早餐|午饭|午餐|晚饭|晚餐|上班|下班|开会|散会|睡觉|出发|到家|[一二三四五六七八九十0-9]+点)(?:之后|后))"
            + "[^，,。！？]+?(?:之后|后面|后)[，,]?再?(?:添加|新增|增加|插入|加|去)(?:一个|个)?(?:途[经径]点)?([^，,。！？]+?)[。！？]?$");
    private static final Pattern INSERT_BEFORE = Pattern.compile(
            "^(?!翻译|他说|她说|怎么说)(?!.*(?:早饭|早餐|午饭|午餐|晚饭|晚餐|上班|下班|开会|散会|睡觉|出发|到家|[一二三四五六七八九十0-9]+点)(?:之前|前))"
            + "[^，,。！？]+?(?:之前|前面|前)[，,]?(?:先去|先?(?:添加|新增|增加|插入|加))(?:一个|个)?(?:途[经径]点)?([^，,。！？]+?)[。！？]?$");
    private static final Pattern COMPOUND_EDIT = Pattern.compile(
            "^(?!翻译|他说|她说|怎么说).+?(?:不要了|不去了|删掉)[，,]?再(?:帮我)?(?:找|加|去)(.+)$");
    private static final Pattern REPLACEMENT = Pattern.compile(
            "^(?:请|帮我|再)*换(?:一家|一个|个)(?!音乐|歌|频道)(.+)$");
    private static final Pattern EDIT_TARGET = Pattern.compile(
            "^.+?(?:换成|改成|改为|(?:之后|后面|后)[，,]?再?(?:加|去))(.+)$");

    static boolean editingPlace(SessionContext context, String text) {
        var summary = BusinessTurn.from(context);
        if (summary == null || !Boolean.TRUE.equals(context.attrs().get(BusinessTurn.EDIT))
                || (!summary.navigationActive() && !"navigation".equals(summary.focus()))) return false;
        String pending = summary.navigation().get("pendingEdit");
        return "ADD".equals(pending) || "REPLACE".equals(pending) || EDIT_PLACE.matcher(text).find()
                || INSERT_AFTER.matcher(text).matches() || INSERT_BEFORE.matcher(text).matches()
                || COMPOUND_EDIT.matcher(text).matches() || REPLACEMENT.matcher(text).matches();
    }

    static boolean matchesNewPlace(String text, String name) {
        if (name.isBlank()) return false;
        String utterance = text.replaceAll("\\s+", "");
        // A named old stop or an insertion anchor is not the place the user wants to add.
        for (var pattern : List.of(INSERT_BEFORE, INSERT_AFTER, COMPOUND_EDIT, EDIT_TARGET, REPLACEMENT)) {
            var match = pattern.matcher(utterance);
            if (match.matches()) return match.group(1).contains(name);
        }
        return utterance.contains(name);
    }

    // A model may return both the route anchor and the new stop. Only the device
    // can resolve the anchor. Search the spoken new place, preserving the device fix.
    static void bindBeforeTarget(ObjectNode args, String text) {
        var match = INSERT_BEFORE.matcher(text);
        if (!match.matches()) match = INSERT_AFTER.matcher(text);
        if (!match.matches() || !args.path("destinations").isArray()) return;
        String target = match.group(1).strip();
        if (target.isBlank()) return;
        args.putArray("destinations").add(target);
        if (!target.contains(args.path("city").asText("").replaceFirst("市$", ""))) args.remove("city");
    }
}
