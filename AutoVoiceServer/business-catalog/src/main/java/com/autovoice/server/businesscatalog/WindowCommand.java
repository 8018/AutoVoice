package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.Intent;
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
    private static final String OPEN_VERBS = "打开|开启|开|降下(?:去|来)?|摇下(?:去|来)?|放下|拉开";
    private static final Pattern OPEN_REQUEST = instruction(OPEN_VERBS);
    private static final String CLOSE_VERBS = "关闭|关上|关好|关掉|关|升起(?:来)?|升上(?:去|来)?|摇上(?:去|来)?|拉上|合上";
    private static final Pattern CLOSE_REQUEST = instruction(CLOSE_VERBS);
    private static final Pattern SPACES = Pattern.compile("[\\s\\p{Z}]+");

    private static Pattern receipt(String verbs) {
        String change = "(?:" + verbs + ")";
        // Require a completion marker, whether the object precedes or follows the verb.
        String scope = "(?:都|全部|全都|完全|全部都)?";
        String completed = "(?:已(?:经)?|成功)(?:为|帮)?[你您]?(?:把|将)?(?:成功)?" + scope;
        return Pattern.compile(completed + "(?:" + change + "了?" + TARGET + "|" + TARGET + scope + "被?" + change + ")"
                + "|" + TARGET + scope + "(?:" + completed + "被?" + change + "|被?" + change + "(?:[了啦]|成功))"
                + "|" + change + "了" + TARGET);
    }

    private static final Pattern OPENED = receipt(OPEN_VERBS);
    private static final Pattern CLOSED = receipt(CLOSE_VERBS);

    // Exempt only the matched statement. A subsequent claim in the same reply
    // must still be checked, even if the first was a question or reported failure.
    private static final Pattern NEGATED = Pattern.compile("(?:没有|没能|未能|并非|尚未|未|没|是否|有没有|是不是)$");
    private static final Pattern QUESTION = Pattern.compile("(?:了|啦)?(?:吗|么|嘛|[?？])");

    private static boolean claims(Pattern receipt, String text) {
        var matches = receipt.matcher(text);
        while (matches.find()) {
            int start = matches.start();
            if (NEGATED.matcher(text).region(Math.max(0, start - 3), start).find()) continue;
            if (QUESTION.matcher(text).region(matches.end(), text.length()).lookingAt()) continue;
            return true;
        }
        return false;
    }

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

    /** A standalone success message is not a vehicle execution receipt. */
    public boolean permitsOutput(Intent intent, String speech) {
        if (!permits(intent)) return false;
        if (speech == null || !speech.contains("窗")) return true;
        String text = SPACES.matcher(speech).replaceAll("");
        boolean action = intent != null && "window".equals(intent.domain());
        return (action && this == OPEN || !claims(OPENED, text))
                && (action && this == CLOSE || !claims(CLOSED, text));
    }

    public boolean permits(Intent intent) {
        return intent == null || !"window".equals(intent.domain())
                || this != NONE && action.equals(intent.intent()) && intent.slots().isEmpty();
    }
}
