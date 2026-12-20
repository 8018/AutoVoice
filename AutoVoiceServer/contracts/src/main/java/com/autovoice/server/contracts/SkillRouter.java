package com.autovoice.server.contracts;

import java.util.List;

/** Shared skill ranges, request context and routing result. */
public final class SkillRouter {
    private SkillRouter() {}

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

    public static String normalizeRange(String value) {
        if (value == null) return "";
        String normalized = value.strip().toLowerCase();
        return SUPPORTED_RANGES.contains(normalized) ? normalized : "";
    }

    public static boolean isSupportedRange(String value) {
        return SUPPORTED_RANGES.contains(normalizeRange(value));
    }
}
