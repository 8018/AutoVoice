package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.tools.FunctionTool;

import java.util.List;
import java.util.regex.Pattern;

/** A window action requires a complete, affirmative instruction in the current input. */
public enum WindowCommand {
    NONE(""), OPEN("power_on"), CLOSE("power_off");

    public static final String CLARIFICATION = "请再说一次需要的车辆操作";
    private final String action;

    WindowCommand(String action) {
        this.action = action;
    }

    // Only a separately negated climate clause may precede the command. Searching
    // for a verb/noun substring would turn quotes, reports and questions into grants.
    private static final String PREFIX = "(?:(?:小麦小麦|你好麦麦|小麦|麦麦)[，,。!！]?)?"
            + "(?:(?:请)?(?:别|不要|不用)(?:打开|开启|开|关上|关闭|关)空调[，,。；;])?"
            + "(?:麻烦你?|请你?)?(?:帮我|给我|替我)?(?:现在|先|再|分别)?";
    private static final String TARGET = "(?:所有的?|全部的?|两边的?|左右|[左右]?[前后]|[左右]侧?|[主副]驾(?:驶)?的?)?"
            + "车?窗(?:户|子|玻璃)?";
    private static final Pattern OPEN_REQUEST = instruction("打开|开启|开|降下(?:去|来)?|摇下(?:去|来)?|放下|拉开");
    private static final Pattern CLOSE_REQUEST = instruction("关闭|关上|关好|关掉|关|升起(?:来)?|升上(?:去|来)?|摇上(?:去|来)?|拉上|合上");
    private static final Pattern SPACES = Pattern.compile("[\\s\\p{Z}]+");

    private static final String CHANGE = "(?:打开|开启|关闭|关上|升起|降下|摇下|摇上)";
    private static final Pattern SUCCESS = Pattern.compile(
            "^(?:(?:好的?|收到|没问题)[，,。！!]?)?(?:我)?(?:已(?:经)?(?:为|帮)?[你您]?(?:把|将)?"
                    + "(?:" + CHANGE + "了?" + TARGET + "|" + TARGET + CHANGE + ")|"
                    + TARGET + "已(?:经)?" + CHANGE + ")(?:了|啦)?[。！!，,]*$");

    private static Pattern instruction(String verbs) {
        String verb = "(?:" + verbs + ")(?:一下)?";
        return Pattern.compile(PREFIX + "(?:" + verb + TARGET
                + "|(?:把|将)?" + TARGET + "(?:都|全部|分别)?" + verb + ")"
                + "(?:吧|啊|呀)?(?:[，,]?谢谢)?[。.!！]*");
    }

    public static WindowCommand from(String currentInput) {
        if (currentInput == null || !currentInput.contains("窗")) return NONE;
        String input = SPACES.matcher(currentInput).replaceAll("");
        if (OPEN_REQUEST.matcher(input).matches()) return OPEN;
        if (CLOSE_REQUEST.matcher(input).matches()) return CLOSE;
        return NONE;
    }

    /** Intersect with the request's grants. A matching utterance cannot add a missing tool. */
    public List<FunctionTool> visible(List<FunctionTool> tools) {
        return this == NONE ? tools.stream()
                .filter(t -> !VehicleAgentTools.CAR_CONTROL.equals(t.name())).toList() : tools;
    }

    public Reply guard(Reply reply) {
        return permitsOutput(reply.intent(), reply.speakText()) ? reply : Reply.ofText(CLARIFICATION);
    }

    /** A standalone success message is not a vehicle execution receipt. */
    public boolean permitsOutput(Intent intent, String speech) {
        if (!permits(intent)) return false;
        if (intent != null && "window".equals(intent.domain())) return true;
        return speech == null || !speech.contains("窗")
                || !SUCCESS.matcher(SPACES.matcher(speech).replaceAll("")).matches();
    }

    public boolean permits(Intent intent) {
        return intent == null || !"window".equals(intent.domain())
                || this != NONE && action.equals(intent.intent()) && intent.slots().isEmpty();
    }
}
