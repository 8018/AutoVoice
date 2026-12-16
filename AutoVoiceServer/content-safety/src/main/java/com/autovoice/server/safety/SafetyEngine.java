package com.autovoice.server.safety;

import com.autovoice.safety.ContentRules;
import java.util.*;

/** Immutable after publication. The admin preview and the serving path evaluate the same snapshot. */
public final class SafetyEngine {
    public record Decision(boolean blocked, String source, Set<ContentRules.Category> categories) {}
    private static final Decision ALLOW = new Decision(false, "NONE", Set.of());
    private static final Decision CUSTOM = new Decision(true, "DICTIONARY", Set.of());
    private static final SemanticClassifier SEMANTIC = new SemanticClassifier();
    private final SafetyPolicy policy;
    private final Node root = new Node();

    private static final class Node {
        final Map<Character, Node> next = new HashMap<>();
        boolean end;
    }

    public SafetyEngine(SafetyPolicy policy) {
        this.policy = policy;
        for (String word : policy.words()) {
            String key = ContentRules.compact(word);
            Node node = root;
            for (int i = 0; i < key.length(); i++)
                node = node.next.computeIfAbsent(key.charAt(i), k -> new Node());
            node.end = true;
        }
    }

    public SafetyPolicy policy() { return policy; }

    public Decision review(String text) {
        if (text == null || text.isEmpty() || ContentRules.REFUSAL.equals(text)) return ALLOW;
        var category = ContentRules.classify(text);
        if (category != null) return new Decision(true, "BASELINE", Set.of(category));
        String key = ContentRules.compact(text);
        if (!root.next.isEmpty() && matches(key)) return CUSTOM;
        var labels = SEMANTIC.classify(key);
        if (labels.isEmpty()) return ALLOW;
        return new Decision(policy.semanticMode() == SafetyPolicy.Mode.ENFORCE, "SEMANTIC", labels);
    }

    private boolean matches(String key) {
        for (int start = 0; start < key.length(); start++) {
            Node node = root;
            for (int i = start; i < key.length(); i++) {
                node = node.next.get(key.charAt(i));
                if (node == null) break;
                if (node.end) return true;
            }
        }
        return false;
    }
}
