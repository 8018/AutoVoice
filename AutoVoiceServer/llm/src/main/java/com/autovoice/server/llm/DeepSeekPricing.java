package com.autovoice.server.llm;

import com.autovoice.server.contracts.invite.CostLedger;
import com.autovoice.server.contracts.invite.CostTicket;
import com.autovoice.server.contracts.invite.ProviderPricing;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;

public final class DeepSeekPricing {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_OUTPUT = 2048;

    private DeepSeekPricing() {}

    public static byte[] encode(ObjectNode body) throws IOException {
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

    public static void settle(CostTicket ticket, JsonNode usage) {
        ProviderPricing.settleDeepSeek(ticket, usage);
    }
}
