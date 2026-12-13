package com.autovoice.server.skillmanager;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.io.IOException;
import java.util.regex.Pattern;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

/** Mask common secret fields, including tool arguments serialized as JSON inside strings. */
final class StudioEvidence {
    private static final Pattern SECRET = Pattern.compile(
            "(?i)^(?:authorization|cookie|password|api[-_]?key|(?:access[-_]?)?token|secret|authValue|reasoning_content)$");
    private static final Pattern INLINE = Pattern.compile(
            "(?i)(bearer\\s+|(?:password|token|api[-_]?key|secret|authValue)\\s*[:=]\\s*)[^\\s&;,]+");

    static String mask(String value) {
        return INLINE.matcher(value).replaceAll("$1[已脱敏]");
    }

    static JsonNode copy(Object source) {
        return clean(JSON.valueToTree(source),0);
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
