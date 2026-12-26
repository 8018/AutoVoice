package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.skill.EvaluationEvidence;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.util.regex.Pattern;

/** Both the evaluator and Studio mask evidence before it crosses their own trust boundary. */
final class StudioEvidence {
    private static final Pattern PHONE = Pattern.compile(
            "(?<![0-9A-Za-z])(?:\\+?86[\\s-]?)?1[3-9]\\d{9}(?![0-9A-Za-z])");
    private static final Pattern PHONE_FIELD = Pattern.compile(
            "(?i)^(?:phone|mobile|tel|telephone|phone[-_]?number|mobile[-_]?number)$");
    private StudioEvidence() {}

    static String mask(String value) {
        if (value == null) return "";
        return PHONE.matcher(EvaluationEvidence.mask(value)).replaceAll("[手机号已脱敏]");
    }

    static JsonNode copy(Object source) {
        return clean(StudioEvidenceJson.JSON.valueToTree(EvaluationEvidence.copy(source)), 0);
    }

    private static JsonNode clean(JsonNode node, int level) {
        if (node == null) return TextNode.valueOf("");
        if (level > 48) return TextNode.valueOf("[内容过深]");
        if (node.isObject()) {
            ObjectNode out = StudioEvidenceJson.JSON.createObjectNode();
            node.fields().forEachRemaining(entry -> out.set(entry.getKey(),
                    PHONE_FIELD.matcher(entry.getKey()).matches() ? TextNode.valueOf("[已脱敏]")
                            : clean(entry.getValue(), level + 1)));
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = StudioEvidenceJson.JSON.createArrayNode();
            node.forEach(item -> out.add(clean(item, level + 1)));
            return out;
        }
        if (!node.isTextual()) return node;
        return TextNode.valueOf(mask(node.textValue()));
    }

    private static final class StudioEvidenceJson {
        static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    }
}
