package com.autovoice.server.contracts.skill;

import com.autovoice.server.contracts.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.io.IOException;
import java.util.regex.Pattern;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Mask common secret fields, including tool arguments serialized as JSON inside strings. */
public final class EvaluationEvidence {
    private EvaluationEvidence() {}
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SECRET = Pattern.compile(
            "(?i)^(?:authorization|cookie|password|api[-_]?key|(?:access[-_]?)?token|key|secret|authValue|reasoning_content"
                    + "|latitude|longitude|lat|lng|lon|coordinates|locations?|locationContext|address|formatted_address|origin|destination|rawSemantic|queryRef|evidenceRefs?)$");
    private static final Pattern QUERY = Pattern.compile("(?i)(https?://[^\\s?\"<>]+)\\?[^\\s\"<>]*");
    private static final Pattern COORDINATES = Pattern.compile("[-+]?\\d{1,3}\\.\\d+\\s*[,，]\\s*[-+]?\\d{1,3}\\.\\d+");
    private static final Pattern INLINE = Pattern.compile(
            "(?i)(bearer\\s+|(?:password|token|api[-_]?key|secret|authValue)\\s*[:=]\\s*)[^\\s&;,]+");

    public static String mask(String value) {
        String safe = QUERY.matcher(value).replaceAll("$1?[已脱敏]");
        return INLINE.matcher(COORDINATES.matcher(safe).replaceAll("[位置已脱敏]")).replaceAll("$1[已脱敏]");
    }

    /** Return a detached tree of JDK maps, lists and scalars, never codec-specific nodes. */
    public static Object copy(Object source) {
        return JSON.convertValue(clean(JSON.valueToTree(source), 0), Object.class);
    }

    private static JsonNode clean(JsonNode n,int level) {
        if(level>48) return TextNode.valueOf("[内容过深]");
        if(n.isObject()) {
            var obj=JSON.createObjectNode();
            n.fields().forEachRemaining(e->obj.set(e.getKey(), SECRET.matcher(e.getKey()).matches()
                    ?TextNode.valueOf("[已脱敏]"):clean(e.getValue(),level+1)));
            return obj;
        }
        if(n.isArray()) {
            var list=JSON.createArrayNode();
            n.forEach(item->list.add(clean(item,level+1)));
            return list;
        }
        if(!n.isTextual()) return n;
        String text=n.textValue();
        String stripped=text.stripLeading();
        if(stripped.startsWith("{") || stripped.startsWith("[")) {
            try {
                JsonNode parsed=JSON.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readTree(text);
                JsonNode safe=clean(parsed,level+1);
                if(!parsed.equals(safe)) return TextNode.valueOf(safe.toString());
            } catch(IOException ignored) { /* A free-form message can start with a bracket. */ }
        }
        return TextNode.valueOf(mask(text));
    }
}
