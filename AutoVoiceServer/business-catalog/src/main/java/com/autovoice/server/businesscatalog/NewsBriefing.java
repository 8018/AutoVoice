package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.dialogue.Reply;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Only a validated search in the opening round can offer a deferred briefing. */
public final class NewsBriefing {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final NewsSlot slot;

    private NewsBriefing(NewsSlot slot) {
        this.slot = slot;
    }

    public static Optional<NewsBriefing> from(SessionContext context, int round, String tool,
                                               String arguments, String content) {
        if (round != 1 || context == null || !(context.attrs().get(NewsSlot.KEY) instanceof NewsSlot slot)
                || !"web_search".equals(tool)) return Optional.empty();
        try {
            var data = MAPPER.readTree(content);
            var mode = data.path("mode").asText();
            if (!List.of("news", "city", "local", "international").contains(mode)
                    || !mode.equals(MAPPER.readTree(arguments).path("mode").asText())
                    || (List.of("city", "local").contains(mode) && missingText(data, "city"))
                    || !data.path("results").isArray() || data.path("results").isEmpty()) return Optional.empty();
            for (var item : data.path("results")) {
                for (String field : List.of("title", "source", "date", "url"))
                    if (missingText(item, field)) return Optional.empty();
                OffsetDateTime.parse(item.path("date").asText());
                var uri = URI.create(item.path("url").asText());
                if (uri.getHost() == null || !List.of("https", "http").contains(uri.getScheme()))
                    return Optional.empty();
            }
            return Optional.of(new NewsBriefing(slot));
        } catch (IOException | RuntimeException invalid) {
            return Optional.empty();
        }
    }

    private static boolean missingText(com.fasterxml.jackson.databind.JsonNode object, String field) {
        String value = object.path(field).textValue();
        return value == null || value.isBlank();
    }

    /** Publish the action only after this request's slot has accepted the generator. */
    public Optional<Reply> prepare(NewsSlot.Generation generation, Runnable cancel) {
        if (!slot.prepare(generation, cancel)) return Optional.empty();
        Intent intent = Intent.of("1.0", "news", "read_briefing", Map.of(), 1.0, "llm.news", "{}");
        return Optional.of(Reply.ofAction(intent, SpeakTexts.speak(intent)));
    }
}
