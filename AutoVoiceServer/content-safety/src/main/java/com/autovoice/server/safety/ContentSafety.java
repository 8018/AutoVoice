package com.autovoice.server.safety;

import com.autovoice.safety.ContentRules;
import com.autovoice.server.contracts.ContentSafetyPolicy;
import com.autovoice.server.contracts.RequestMemory;
import com.autovoice.server.contracts.SessionContext;
import java.util.function.Function;

/** Independent of the answer model. Only metadata is emitted for denied content. */
public final class ContentSafety {
    private ContentSafety() {}
    public static final String REFUSAL = ContentRules.REFUSAL;
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private static final System.Logger AUDIT = System.getLogger(ContentSafety.class.getName());
    private static final SafetyEngine DEFAULT = new SafetyEngine(SafetyPolicy.defaults());
    private static final java.util.regex.Pattern REFERENCE = java.util.regex.Pattern.compile(
            "那里|这里|那边|那位|这个人|那个人|这个地方|他们|她们|这些人|这群人|那群人|那儿|那种|这个群体|thosepeople|there");
    // One policy source per service process. Null denotes a configured, not yet initialized source.
    private static volatile SafetyEngine current = DEFAULT;

    static void install(SafetyEngine engine) { current = engine; }
    static void reset() { current = DEFAULT; }

    public static void requireAllowed(String stage, String text) {
        if (blocked(stage, text)) throw new ContentSafetyPolicy.Blocked();
    }

    public static boolean blocked(String stage, String text) {
        if (text == null || text.isEmpty() || REFUSAL.equals(text)) return false;
        var snapshot = current;
        if (snapshot == null) return true;
        return denied(text, value -> {
            var result = snapshot.review(value);
            if (!"NONE".equals(result.source())) AUDIT.log(System.Logger.Level.INFO,
                    "content_review stage={0} block={1} source={2} category={3} version={4} rules={5} model={6}",
                    stage, result.blocked(), result.source(), result.categories(), snapshot.policy().version(),
                    ContentRules.VERSION, SemanticClassifier.VERSION);
            return result.blocked() ? result : null;
        });
    }

    static boolean denied(String value, Function<String, ?> classifier) {
        try {
            return classifier.apply(value) != null;
        } catch (RuntimeException unavailable) {
            AUDIT.log(System.Logger.Level.WARNING, "content_classifier_unavailable version={0}", ContentRules.VERSION);
            return true;
        }
    }

    public static boolean blockedPayload(Object payload) {
        if (payload == null) return false;
        try {
            return blocked("payload", JSON.writeValueAsString(payload));
        } catch (com.fasterxml.jackson.core.JsonProcessingException | RuntimeException failure) {
            return true;
        }
    }

    private static final String LAST_LEADER = "safety.lastLeader";
    private static final java.util.regex.Pattern FOLLOW_UP = java.util.regex.Pattern.compile(
            "(?:他|她|这位|那位|此人|这个人|那个人).{0,16}(?:政策|职务|任期|执政|政绩|生平|接班|上台|治国|外交|事迹|是谁)|^(?:继续|接着)(?:说说|讲讲|聊聊)(?:他|她|那位)$");

    public static SessionContext cleanMemory(SessionContext context) {
        if (context == null || !(context.attrs().get(RequestMemory.FIELD) instanceof RequestMemory memory)) return context;
        var clean = memory.turns().stream().filter(turn -> !REFUSAL.equals(turn.replyText())
                && !blocked("memory", turn.userText()) && !blocked("memory", turn.replyText())).toList();
        if (clean.size() == memory.turns().size()) return context;
        var last = memory.turns().getLast();
        if (ContentRules.classify(last.userText()) == ContentRules.Category.POLITICAL_LEADER)
            context = context.withAttr(LAST_LEADER, true);
        return context.withAttr(RequestMemory.FIELD, new RequestMemory(memory.conversationId(),
                memory.requestId(), memory.version(), clean));
    }

    public static boolean blockedInput(String text, SessionContext context) {
        if (blocked("input", text)) return true;
        if (context != null && Boolean.TRUE.equals(context.attrs().get(LAST_LEADER))
                && text != null && text.length() <= 128 && FOLLOW_UP.matcher(ContentRules.compact(text)).find())
            return true;
        if (context == null || !(context.attrs().get(RequestMemory.FIELD) instanceof RequestMemory memory)
                || memory.turns().isEmpty() || text == null) return false;
        var last = memory.turns().getLast();
        if (blocked("context", tail(last.userText()) + text)) return true;
        return text.length() <= 128 && !last.replyText().isBlank()
                && REFERENCE.matcher(ContentRules.compact(text)).find()
                && blocked("reference", tail(last.replyText()) + text);
    }

    private static String tail(String text) {
        int count = text.codePointCount(0, text.length());
        return count <= 64 ? text : text.substring(text.offsetByCodePoints(0, count - 64));
    }
}
