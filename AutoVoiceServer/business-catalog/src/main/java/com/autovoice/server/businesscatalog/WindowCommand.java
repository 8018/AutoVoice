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

    private static final Pattern LINE_BREAK = Pattern.compile("\\R+");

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
    private static final String COUNT = "[一二两三四五六七八九十0-9]{1,2}次";
    private static final String RETRY = "后来|之后|稍后|过后|最终|最后|终于|还是|就|重新|再次|第" + COUNT
            + "|(?:重试|再试|尝试|试)(?:了?" + COUNT + ")?后?";
    // ASR can omit punctuation between an answer and a follow-up question.
    private static final Pattern CLAUSE = Pattern.compile("[，,。.!！；;：:]|(?<=[?？])|但是?|却|随后|然而|而是|而且|接着|(?:请?[您你]?|[您你]请)放心|担心"
            + "|不过|可是|可(?=[现已我又]|" + RETRY + ")"
            + "|(?=请问|还(?:需要|有|想|要)|是否还)");
    // A degree can follow the verb or its object. Keep it bounded so an unrelated
    // object (e.g. 音量) or another predicate cannot be part of the same result.
    private static final String DEGREE = "(?:到位|[到至]?(?:一半|一点点?儿?|一些|一条?缝(?:隙)?|[顶底]部?|最[高低大小](?:处|点|位置)?"
            + "|[0-9０-９]{1,3}[%％]|百分之[零一二三四五六七八九十百0-9]{1,3}))";
    // Output descriptions are broader than command verbs. Do not grant extra inputs
    // or interpret a single character inside 开关, 开始, 开裂 or 关注 as an action.
    private static final String POSITION = "(?<![安完])[半全][开闭关](?=的?状态|[了啦吗么嘛?？您你]|$)";
    private static final String OUTCOME = "打开|开启|开好|关闭|关[上好掉严妥紧牢死]|合[上拢]|闭合|摇[上下]|拉[开上]|放下"
            + "|[升降](?:起|上|下|到|至|高|低)|" + POSITION + "|(?<!开)[开关](?=车?窗|[了啦着好完到至]|" + DEGREE + "|$)";
    private static final Pattern CHANGE = Pattern.compile(OUTCOME);
    private static final Pattern RESULT = Pattern.compile("已|成功|完毕|完成|到位|状态|[了啦]|开着|关着|关好|关妥|" + POSITION);
    private static final Pattern NEGATED = Pattern.compile("没|未|不|无法|失败|并非|别|勿|是否|有无|能否|是不是|并无");
    // Match only the object and qualifiers of this predicate. An arbitrary gap
    // before a failure could swallow a separate successful action.
    private static final String ATTEMPT = "(?:(?:[一二两三四1-4]扇)?(?:[前后]排的?|[左右]?[前后]的)?"
            + TARGET + ")?(?:了?" + DEGREE + ")?(?:的?(?:操作|动作|尝试|指令))?";
    private static final Pattern FAILED = Pattern.compile(ATTEMPT
            + "(?:的?时候?)?[也都均又]?(?:并|仍然|仍|还是|还|已(?:经)?|再次|最终)?(?:执行)?"
            + "(?:不了|失败|(?:没有|没|未|不)(?:能?(?:执行)?(?:成功|完成|生效)|能))[了啦]?");
    private static final Pattern QUESTION = Pattern.compile("[吗么嘛?？][?？]*$");

    // A question marker can qualify the outcome or its object, not a later predicate.
    private static final Pattern ASK_ABOUT_CHANGE = Pattern.compile(
            "(?:了|啦|去|来|好|着|的|状态|成功|完成|完毕|操作){0,8}"
                    + ATTEMPT + "(?:的?状态)?(?:(?:已(?:经)?)?(?:成功|完成|完毕))?(?:了|啦)?(?:这?是真的|没有|没|对|是|吧|呢|了没)?"
                    + "(?:[吗么嘛]?[?？]+|[吗么嘛])");

    static boolean mentionsWindow(String input) {
        return input != null && SUBJECT.matcher(input).find();
    }

    // Keep the implied subject only through bounded timing, retry and aspect
    // modifiers. A new noun such as 空调 or 新闻 must break this match.
    private static final String MODIFIER = RETRY + "|现在|已经|[已现我替帮为给您你又再]";
    private static final String ENDING = "[了啦]?[哦啊呀]?";
    private static final Pattern IMPLIED = Pattern.compile(
            "(?:已经是|" + MODIFIER + "|好[的嘞]?|均|都|全部|完全|成功|处于){0,10}"
                    + "(?:" + OUTCOME + ")(?:来|去|着|了?" + DEGREE + ")?"
                    + "(?:的?状态|成功|完毕|完成)?" + ENDING);

    private static final Pattern OPERATION = Pattern.compile(
            "(?:操作|指令|控制|执行|处理|办|重试)(?:已(?:经)?)?(?:成功|完成|完毕|好了)|完成.{0,12}窗操作");
    private static final Pattern COMPLETED = Pattern.compile(
            "(?:好的?|我|已经|现在|[已现替帮为给您你]|成功){0,8}(?:执行|操作|处理|办)(?:好|完成|完毕|成功)?[了啦]?");

    // A bare "now succeeded" can refer back to a stated window attempt. Only
    // accept that interpretation for a complete continuation with no new subject.
    private static final Pattern CONTINUATION = Pattern.compile(
            "(?:" + MODIFIER + "|指令|操作|执行){0,10}(?:成功|完成|完毕)" + ENDING);

    private static boolean claimsContinuation(String clause, int start, int end, boolean question) {
        var result = CONTINUATION.matcher(clause).region(start, end);
        if (!question) return result.matches();
        return result.lookingAt() && !ASK_ABOUT_CHANGE.matcher(clause).region(result.end(), end).matches();
    }

    private static boolean claimsOperation(String clause, int start, int end, boolean question) {
        if (start > 0 && claimsContinuation(clause, start, end, question)) return true;
        var operation = OPERATION.matcher(clause).region(start, end);
        return operation.find() && !NEGATED.matcher(clause).region(start, end).find()
                && !(question && ASK_ABOUT_CHANGE.matcher(clause).region(operation.end(), end).matches());
    }

    private static boolean claims(String text, boolean checkImplicit) {
        boolean topic = false;
        for (String clause : CLAUSE.split(text)) {
            if (clause.isBlank()) continue;
            boolean explicit = mentionsWindow(clause);
            topic |= explicit;
            if (!RESULT.matcher(clause).find()) continue;
            boolean question = QUESTION.matcher(clause).find();
            if (!explicit) {
                if (!topic && !checkImplicit) continue;
                if (topic && claimsContinuation(clause, 0, clause.length(), question)) return true;
                if (COMPLETED.matcher(clause).matches()) return true;
                // Test an implied predicate before the question suffix just as for an
                // explicit subject. A follow-up question cannot mask a completed change.
                var implied = IMPLIED.matcher(clause);
                if (!(question ? implied.lookingAt() : implied.matches())) continue;
            }
            var change = CHANGE.matcher(clause);
            var failed = FAILED.matcher(clause);
            int segment = 0;
            int start = 0;
            while (change.find()) {
                if (failed.region(change.end(), clause.length()).lookingAt()) {
                    // ASR may join two predicates without punctuation. Consume the
                    // failure so its negation cannot qualify the next change.
                    if (claimsOperation(clause, segment, change.start(), false)) return true;
                    segment = failed.end();
                    start = segment;
                    continue;
                }
                if (!NEGATED.matcher(clause).region(start, change.end()).find()
                        && !(question && ASK_ABOUT_CHANGE.matcher(clause).region(change.end(), clause.length()).matches()))
                    return true;
                start = change.end();
            }
            if (explicit && claimsOperation(clause, segment, clause.length(), question)) return true;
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

    boolean permitsOutput(Intent intent, String speech, boolean checkImplicit) {
        if (!permits(intent)) return false;
        if (speech == null) return true;
        boolean action = intent != null && "window".equals(intent.domain());
        if (!action && !checkImplicit && !speech.contains("窗")) return true;
        String text = FORMATTING.matcher(speech).replaceAll("");
        if (!action) {
            // Check both line-wrapped words and distinct sentences. Markdown paragraphs
            // must not let the last question mark qualify an earlier assertion.
            if (claims(text, checkImplicit)) return false;
            var breaks = LINE_BREAK.matcher(speech);
            return !breaks.find() || !claims(FORMATTING.matcher(breaks.replaceAll("。")).replaceAll(""), checkImplicit);
        }
        return (this == OPEN ? OPENED : CLOSED).matcher(text).matches();
    }

    public boolean permits(Intent intent) {
        return intent == null || !"window".equals(intent.domain())
                || this != NONE && action.equals(intent.intent()) && intent.slots().isEmpty();
    }
}
