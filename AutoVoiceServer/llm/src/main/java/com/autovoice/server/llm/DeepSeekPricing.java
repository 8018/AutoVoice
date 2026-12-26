package com.autovoice.server.llm;

import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.cost.CostTicket;
import com.autovoice.server.contracts.invite.ProviderPricing;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;

public final class DeepSeekPricing {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_OUTPUT = 2048;

    private DeepSeekPricing() {}

    public static byte[] encode(byte[] request) throws IOException {
        if (!(JSON.readTree(request) instanceof ObjectNode body)) throw new IOException("invalid model request");
        return encodeBody(body);
    }

    static byte[] encodeBody(ObjectNode body) throws IOException {
        body.put("max_tokens", MAX_OUTPUT);
        if (body.path("stream").asBoolean()) body.withObject("/stream_options").put("include_usage", true);
        byte[] bytes = JSON.writeValueAsBytes(body);
        quote(bytes.length);
        return bytes;
    }

    /** At most 256 KiB UTF-8 + 1024 template tokens at 2 CNY/M and 2048 output at 8 CNY/M. */
    public static CostLedger.Quote quote(int bytes) {
        return ProviderPricing.deepSeek(bytes, MAX_OUTPUT);
    }

    public static CostLedger.Quote quote(CostLedger.Service service, int bytes) {
        var model = quote(bytes);
        return new CostLedger.Quote(service, model.ceilingNanos(), model.modelUnits());
    }

    /** Only an unambiguous receipt from a complete stream can release the hold. */
    public static final class StreamReceipt {
        private JsonNode usage;
        private boolean ambiguous;

        public record Frame(boolean refused, boolean validDelta, String finish, String content) {}

        /** Parse each SSE payload once. A receipt-only frame has no text to deliver. */
        public Frame read(String wire) throws IOException {
            var chunk = JSON.readTree(wire);
            if (chunk == null) throw new IOException("missing model frame");
            if (observe(chunk)) return null;
            var choice = chunk.path("choices").path(0);
            var delta = choice.path("delta");
            String finish = choice.path("finish_reason").asText("");
            return new Frame("content_filter".equals(finish) || !delta.path("refusal").asText("").isBlank(),
                    delta.isObject() && !delta.hasNonNull("tool_calls") && !delta.hasNonNull("function_call"),
                    finish, delta.path("content").asText(""));
        }

        boolean observe(JsonNode chunk) throws IOException {
            if (chunk.hasNonNull("error")) throw new IOException("model stream failed");
            if (usage != null) ambiguous = true; // More data after a purported final receipt.
            if (chunk.hasNonNull("usage")) {
                usage = chunk.get("usage");
            }
            return chunk.has("usage") && (!chunk.has("choices")
                    || (chunk.path("choices").isArray() && chunk.path("choices").isEmpty()));
        }

        public void complete(CostTicket ticket) {
            if (!ambiguous) settle(ticket, usage);
        }
    }

    static void settle(CostTicket ticket, JsonNode usage) {
        ProviderPricing.settleDeepSeek(ticket, counters(usage));
    }

    private static ProviderPricing.Usage counters(JsonNode usage) {
        if (usage == null || !usage.isObject()) return null;
        return ProviderPricing.Usage.read(key -> {
            var node = usage.get(key);
            if (node == null) return null;
            return node.isIntegralNumber() && node.canConvertToInt() ? node.intValue() : -1;
        });
    }
}
