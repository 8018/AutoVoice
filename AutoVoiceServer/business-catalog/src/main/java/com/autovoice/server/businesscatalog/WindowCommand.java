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
    private static final Pattern FORMATTING = Pattern.compile("[\\s\\p{Z}\\p{Cf}*_`]+");

    // Feedback for a structured action must be one complete, direction-matched
    // acknowledgement. Do not authorize arbitrary prose by looking for a safe prefix.
    private static Pattern acknowledgement(String verbs) {
        String modifier = "(?:现在|现|已(?:经)?|均|都|全部|全都|完全|全|成功|被我?|是|处于|给|[替帮为给][您你]|把|将)";
        String target = "(?:[前后]排)?" + TARGET;
        String verb = "(?:" + verbs + ")(?:状态)?[了啦]?";
        return Pattern.compile("(?:好的[，,]?)?我?" + modifier + "{0,6}(?:" + target + modifier + "{0,6}" + verb
                + "|" + verb + "(?:" + target + "[了啦]?)?)[。.!！]?");
    }

    private static final Pattern OPENED = acknowledgement(OPEN_VERBS);
    private static final Pattern CLOSED = acknowledgement(CLOSE_VERBS);

    // Without an action, look for an asserted outcome, independently of the
    // position of the subject, aspect marker, modifiers or verb. A second clause
    // can omit the subject. Neither negation nor interrogation carries over.
    private static final Pattern SUBJECT = Pattern.compile("窗(?!口|帘|台|外|边|旁|前(?!排)|花|景)");
    private static final Pattern CLAUSE = Pattern.compile("[，,。.!！；;：:\\n]|(?<=[?？])|但是?|却|随后|然而|放心|担心");
    private static final Pattern CHANGE = Pattern.compile("(?!开关)(?<!开)(?:" + OPEN_VERBS + "|" + CLOSE_VERBS + ")");
    private static final Pattern RESULT = Pattern.compile("已|成功|完毕|完成|到位|状态|[了啦]|开着|关着|关好|关妥");
    private static final Pattern NEGATED = Pattern.compile("没|未|不|无法|失败|并非|别|勿|是否|有无|能否|是不是|并无");
    private static final Pattern FAILED = Pattern.compile("不了|失败|未成功|没有成功|不成功|未完成");
    private static final Pattern QUESTION = Pattern.compile("[吗么嘛?？][?？]*$");

    static boolean mentionsWindow(String input) {
        return input != null && SUBJECT.matcher(input).find();
    }

    private static final Pattern IMPLIED = Pattern.compile(
            "(?:好[的嘞]?|我|已经是|已经|现在|[已现均都替帮为给您你又再]|全部|完全|成功|处于){0,10}"
                    + "(?:" + OPEN_VERBS + "|" + CLOSE_VERBS + ")(?:状态|成功|完毕|完成)?[了啦]?");

    private static final Pattern OPERATION = Pattern.compile(
            "(?:操作|指令|控制|执行|处理|办)(?:已(?:经)?)?(?:成功|完成|完毕|好了)|完成.{0,12}窗操作");
    private static final Pattern COMPLETED = Pattern.compile(
            "(?:好的?|我|已经|现在|[已现替帮为给您你]|成功){0,8}(?:执行|操作|处理|办)(?:好|完成|完毕|成功)?[了啦]?");

    private static boolean claims(String text, boolean windowInput) {
        boolean topic = false;
        for (String clause : CLAUSE.split(text)) {
            if (clause.isBlank()) continue;
            boolean explicit = mentionsWindow(clause);
            topic |= explicit;
            if (QUESTION.matcher(clause).find() || !RESULT.matcher(clause).find()) continue;
            if (explicit && OPERATION.matcher(clause).find() && !NEGATED.matcher(clause).find()) return true;
            if (!explicit) {
                if (!topic && !windowInput) continue;
                if (COMPLETED.matcher(clause).matches()) return true;
                if (!IMPLIED.matcher(clause).matches()) continue;
            }
            var change = CHANGE.matcher(clause);
            int start = 0;
            while (change.find()) {
                if (!NEGATED.matcher(clause).region(start, change.end()).find()
                        && !FAILED.matcher(clause).region(change.end(), clause.length()).lookingAt())
                    return true;
                start = change.end();
            }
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
        return permitsOutput(intent, speech, this != NONE);
    }

    boolean permitsOutput(Intent intent, String speech, boolean windowInput) {
        if (!permits(intent)) return false;
        if (speech == null) return true;
        boolean action = intent != null && "window".equals(intent.domain());
        if (!action && !windowInput && !speech.contains("窗")) return true;
        String text = FORMATTING.matcher(speech).replaceAll("");
        if (!action) return !claims(text, windowInput);
        return (this == OPEN ? OPENED : CLOSED).matcher(text).matches();
    }

    public boolean permits(Intent intent) {
        return intent == null || !"window".equals(intent.domain())
                || this != NONE && action.equals(intent.intent()) && intent.slots().isEmpty();
    }
}
