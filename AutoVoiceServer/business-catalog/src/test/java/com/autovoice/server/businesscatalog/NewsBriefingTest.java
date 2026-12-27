package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.SessionContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class NewsBriefingTest {
    private static final String REQUEST = "{\"mode\":\"news\"}";
    private static final String RESULT = """
            {"mode":"news","city":"上海","results":[{"title":"天气","source":"测试",
            "date":"2026-12-15T11:00:00+08:00","url":"https://example.org"}]}
            """;

    private static SessionContext context(NewsSlot slot) {
        return new SessionContext("s", "zh", Map.of(NewsSlot.KEY, slot));
    }

    @Test
    void onlyOpeningSearchWithValidatedSourcesCanReachSlot() {
        var ctx = context((generation, cancel) -> fail("validation must not reserve a slot"));
        assertTrue(NewsBriefing.from(null, 1, "web_search", REQUEST, RESULT).isEmpty());
        assertTrue(NewsBriefing.from(new SessionContext("s", "zh", Map.of()), 1,
                "web_search", REQUEST, RESULT).isEmpty());
        assertTrue(NewsBriefing.from(ctx, 2, "web_search", REQUEST, RESULT).isEmpty());
        assertTrue(NewsBriefing.from(ctx, 1, "other", REQUEST, RESULT).isEmpty());
        assertTrue(NewsBriefing.from(ctx, 1, "web_search", "invalid", RESULT).isEmpty());
        for (String data : List.of("invalid", "{\"mode\":\"news\",\"results\":[]}",
                RESULT.replace("news", "international"), RESULT.replace("测试", ""),
                RESULT.replace("2026-12-15", "not-a-date"), RESULT.replace("https", "file"),
                RESULT.replace("https://example.org", "/relative"))) {
            assertTrue(NewsBriefing.from(ctx, 1, "web_search", REQUEST, data).isEmpty(), data);
        }
        for (String mode : List.of("city", "local", "international", "news")) {
            String request = REQUEST.replace("news", mode);
            String result = RESULT.replace("news", mode);
            assertTrue(NewsBriefing.from(ctx, 1, "web_search", request, result).isPresent());
            assertEquals(List.of("city", "local").contains(mode),
                    NewsBriefing.from(ctx, 1, "web_search", request, result.replace("上海", "")).isEmpty());
        }
    }

    @Test
    void nullOrNonTextFieldsCannotIdentifyASourceOrLocality() {
        var ctx = context((generation, cancel) -> fail("invalid search"));
        for (String bad : List.of("null", "true", "123")) {
            for (String field : List.of("天气", "测试")) {
                String data = RESULT.replace("\"" + field + "\"", bad);
                assertTrue(NewsBriefing.from(ctx, 1, "web_search", REQUEST, data).isEmpty(), data);
            }
            String local = RESULT.replace("news", "local").replace("\"上海\"", bad);
            assertTrue(NewsBriefing.from(ctx, 1, "web_search", REQUEST.replace("news", "local"), local).isEmpty());
        }
    }

    @Test
    void admissionPrecedesActionAndForwardsCancellationWithoutRunningTheGeneration() {
        NewsSlot.Generation deferred = out -> fail("generation must wait for dispatch");
        var cancelled = new AtomicBoolean();
        var cancel = new AtomicReference<Runnable>();
        var rejected = context((generation, stop) -> false);
        assertTrue(NewsBriefing.from(rejected, 1, "web_search", REQUEST, RESULT).orElseThrow()
                .prepare(deferred, () -> cancelled.set(true)).isEmpty());
        var accepted = context((generation, stop) -> {
            assertSame(deferred, generation);
            cancel.set(stop);
            return true;
        });
        var reply = NewsBriefing.from(accepted, 1, "web_search", REQUEST, RESULT).orElseThrow()
                .prepare(deferred, () -> cancelled.set(true)).orElseThrow();
        assertEquals("read_briefing", reply.intent().intent());
        assertEquals(SpeakTexts.speak(reply.intent()), reply.speakText());
        assertFalse(cancelled.get());
        cancel.get().run();
        assertTrue(cancelled.get());
    }
}
