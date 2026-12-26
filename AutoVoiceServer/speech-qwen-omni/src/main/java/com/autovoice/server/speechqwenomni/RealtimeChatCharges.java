package com.autovoice.server.speechqwenomni;

import com.autovoice.server.businesscatalog.speech.RealtimeChatSink;
import com.autovoice.server.contracts.cost.CostLedger.Amount;
import com.autovoice.server.contracts.AttemptTicket;
import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Confined to the session event worker. Never persist response IDs or raw supplier data. */
final class RealtimeChatCharges {
    private final RealtimeChatSink sink;
    private final Map<String, Answer> answers = new HashMap<>();
    private AttemptTicket pending;
    private int count;

    RealtimeChatCharges(RealtimeChatSink sink) { this.sink = sink; }

    void speechStarted() {
        // Semantic VAD starts responses automatically. Reserve at the earliest speech signal.
        if (pending == null) pending = sink.reserveResponse();
    }

    boolean created(String id) {
        if (!id.isEmpty() && answers.containsKey(id)) return false;
        if (id.length() > 256 || ++count > 256) throw new IllegalStateException("chat response limit");
        // Some peers omit the VAD notification. Do not release output until admitted.
        speechStarted();
        answers.put(id, new Answer(pending));
        pending = null;
        return true;
    }

    void delta(String id, String type, JsonNode event) {
        Answer answer = answers.get(id);
        if (answer == null) throw new IllegalStateException("unbound chat output");
        if (answer.done) return;
        String value = event.path("delta").asText("");
        if ("response.audio.delta".equals(type)) {
            answer.base64Bytes += value.length();
        } else {
            answer.textBytes += value.getBytes(StandardCharsets.UTF_8).length;
        }
        // Bound even interrupted answers whose playback is suppressed. 30 s PCM24 and
        // 4096 UTF-8 bytes are local safety cutoffs, independent of supplier tokenization.
        if (answer.base64Bytes > 30L * 48_000 * 4 / 3 || answer.textBytes > 4096) {
            throw new IllegalStateException("chat output limit");
        }
    }

    void done(String id, JsonNode usage) {
        Answer answer = answers.get(id);
        if (answer == null || answer.settled) return;
        answer.done = true;
        if (id.isEmpty()) return; // A replay cannot be distinguished from another ordered reply.
        Amount amount = parse(usage);
        if (amount == null) return;
        answer.settled = true;
        answer.ticket.settle(amount);
        // Leave room for another 2048 output tokens at the highest rate. A growing
        // history can otherwise consume the next reservation before streaming starts.
        if (amount.nanos() >= RealtimeChatSink.RESPONSE_RESERVATION_NANOS ||
                amount.inputTokens() * 10_000L + amount.audioIn() * 80_000L >= 800_000_000L) {
            throw new IllegalStateException("chat cost limit");
        }
    }

    private static final class Answer {
        final AttemptTicket ticket;
        long base64Bytes;
        long textBytes;
        boolean done;
        boolean settled;

        Answer(AttemptTicket ticket) { this.ticket = ticket; }
    }

    static Amount parse(JsonNode usage) {
        try {
            JsonNode in = details(usage, "input");
            JsonNode out = details(usage, "output");
            long ti = tokens(in, "text_tokens"), ai = tokens(in, "audio_tokens");
            long to = tokens(out, "text_tokens"), ao = tokens(out, "audio_tokens");
            check(usage, "input_tokens", ti + ai);
            check(usage, "output_tokens", to + ao);
            check(usage, "total_tokens", ti + ai + to + ao);
            // Domestic Plus realtime list price, CNY 10/60 text, 80/300 audio per million.
            return new Amount(ti * 10_000 + to * 60_000 + ai * 80_000 + ao * 300_000,
                    ti, to, ai, ao, 0, 1);
        } catch (IllegalArgumentException ambiguous) {
            return null;
        }
    }

    private static JsonNode details(JsonNode usage, String side) {
        JsonNode details = usage.path(side + "_token_details");
        JsonNode plural = usage.path(side + "_tokens_details");
        if (!plural.isMissingNode() && !details.isMissingNode() && !plural.equals(details))
            throw new IllegalArgumentException("ambiguous chat details");
        return details.isMissingNode() ? plural : details;
    }

    private static long tokens(JsonNode node, String name) {
        JsonNode n = node.path(name);
        if (!n.isIntegralNumber() || !n.canConvertToInt() || n.intValue() < 0)
            throw new IllegalArgumentException("invalid chat tokens");
        return n.intValue();
    }

    private static void check(JsonNode usage, String name, long expected) {
        if (usage.has(name) && tokens(usage, name) != expected)
            throw new IllegalArgumentException("inconsistent chat tokens");
    }
}
