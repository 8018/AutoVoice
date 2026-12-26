package com.autovoice.server.llm;

import com.autovoice.server.contracts.AttemptTicket;
import com.autovoice.server.contracts.invite.ProviderPricing;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;

public final class DeepSeekPricing {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final com.fasterxml.jackson.databind.ObjectReader RECEIPT = JSON.reader()
            .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    static JsonNode response(String wire) throws IOException {
        return RECEIPT.readTree(wire);
    }

    private DeepSeekPricing() {}

    public static byte[] encode(byte[] request) throws IOException {
        if (!(JSON.readTree(request) instanceof ObjectNode body)) throw new IOException("invalid model request");
        return encodeBody(body);
    }

    static byte[] encodeBody(ObjectNode body) throws IOException {
        body.put("max_tokens", ProviderPricing.DEEP_SEEK_MAX_OUTPUT);
        if (body.path("stream").asBoolean()) body.withObject("/stream_options").put("include_usage", true);
        byte[] bytes = JSON.writeValueAsBytes(body);
        quote(bytes.length);
        return bytes;
    }

    /** At most 256 KiB UTF-8 + 1024 template tokens at 2 CNY/M and 2048 output at 8 CNY/M. */
    public static AttemptTicket.Reservation quote(int bytes) {
        return ProviderPricing.deepSeek(bytes, ProviderPricing.DEEP_SEEK_MAX_OUTPUT);
    }

    /** Only an unambiguous receipt from a complete stream can release the hold. */
    public static final class StreamReceipt {
        private JsonNode usage;
        private boolean closed;

        public record Frame(boolean refused, boolean validDelta, String finish, String content) {}

        /** Parse each SSE payload once. A receipt-only frame has no text to deliver. */
        public Frame read(String wire) throws IOException {
            if (usage != null) closed = true; // More data after a purported final receipt.
            JsonNode chunk;
            try {
                chunk = response(wire);
                if (chunk == null || !chunk.isObject() || chunk.hasNonNull("error"))
                    throw new IOException("model stream failed");
            } catch (IOException | RuntimeException failure) {
                closed = true;
                throw failure;
            }
            if (chunk.hasNonNull("usage")) usage = chunk.get("usage");
            if (chunk.has("usage") && (!chunk.has("choices")
                    || (chunk.path("choices").isArray() && chunk.path("choices").isEmpty()))) return null;
            var choice = chunk.path("choices").path(0);
            var delta = choice.path("delta");
            String finish = choice.path("finish_reason").asText("");
            var frame = new Frame("content_filter".equals(finish) || !delta.path("refusal").asText("").isBlank(),
                    delta.isObject() && !delta.hasNonNull("tool_calls") && !delta.hasNonNull("function_call"),
                    finish, delta.path("content").asText(""));
            if (frame.refused() || !frame.validDelta() || !java.util.Set.of("", "stop").contains(frame.finish()))
                closed = true;
            return frame;
        }

        public void complete(AttemptTicket ticket) {
            if (closed) return;
            closed = true;
            settle(ticket, usage);
        }
    }

    static void settle(AttemptTicket ticket, JsonNode usage) {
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
