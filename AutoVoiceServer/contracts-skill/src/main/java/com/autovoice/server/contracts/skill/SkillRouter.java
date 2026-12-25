package com.autovoice.server.contracts.skill;

import com.autovoice.server.contracts.*;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Shared skill ranges, routing metadata, request context and routing result. */
public final class SkillRouter {
    private SkillRouter() {}

    public static final String RANGE_WEATHER = "weather";
    public static final String RANGE_DATETIME = "datetime";
    public static final String RANGE_NEWS = "news";
    public static final String RANGE_CHAT = "chat";
    public static final String RANGE_NONE = "none";
    public static final List<String> BUSINESS_RANGES = List.of(RANGE_WEATHER, RANGE_DATETIME, RANGE_NEWS);
    public static final List<String> SUPPORTED_RANGES = List.of(RANGE_WEATHER, RANGE_DATETIME, RANGE_NEWS, RANGE_CHAT);
    public static final Set<String> RESERVED_RANGES = Set.of(RANGE_NONE, "system");
    private static final Pattern CUSTOM_RANGE = Pattern.compile("[a-z][a-z0-9_-]{1,31}");

    public enum Kind { SYSTEM, BUSINESS, CLARIFY, CHAT, NONE }

    /** Declarative, ReDoS-free routing specification stored with a skill revision. */
    public record RoutingSpec(List<String> keywords, List<String> excludeKeywords, boolean allowFollowUp) {
        public static final RoutingSpec EMPTY = new RoutingSpec(List.of(), List.of(), true);

        public RoutingSpec {
            keywords = normalizeTerms(keywords);
            excludeKeywords = normalizeTerms(excludeKeywords);
        }

        @com.fasterxml.jackson.annotation.JsonIgnore
        public boolean isEmpty() {
            return keywords.isEmpty() && excludeKeywords.isEmpty() && allowFollowUp;
        }

        public boolean hasRules() {
            return !keywords.isEmpty() || !excludeKeywords.isEmpty();
        }

        private static List<String> normalizeTerms(List<String> raw) {
            if (raw == null || raw.isEmpty()) return List.of();
            var out = new LinkedHashSet<String>();
            for (String item : raw) {
                if (item == null) continue;
                String trimmed = item.strip();
                if (!trimmed.isEmpty()) out.add(trimmed);
            }
            return List.copyOf(out);
        }
    }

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
        if (normalized.isEmpty() || RESERVED_RANGES.contains(normalized)) return "";
        if (SUPPORTED_RANGES.contains(normalized)) return normalized;
        return CUSTOM_RANGE.matcher(normalized).matches() ? normalized : "";
    }

    public static boolean isBuiltinBusinessRange(String value) {
        return BUSINESS_RANGES.contains(normalizeRange(value));
    }

    public static boolean isBusinessRange(String value) {
        String normalized = normalizeRange(value);
        return !normalized.isEmpty() && !RANGE_CHAT.equals(normalized);
    }

    public static boolean isSupportedRange(String value) {
        return !normalizeRange(value).isEmpty();
    }
}
