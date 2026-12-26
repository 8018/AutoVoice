package com.autovoice.server.gateway;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;

import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEvent;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEventResult;
import com.autovoice.server.contracts.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.*;
import java.util.*;
import java.util.concurrent.*;

import static com.autovoice.server.gateway.GatewayBusinessDialogueTest.*;
import static org.junit.jupiter.api.Assertions.*;

class GatewaySpeechCommunicationTest {
    private static void submit(Harness h, String type, Object payload) throws Exception {
        h.handler.handleMessage(h.socket, new TextMessage(JSON.writeValueAsString(Map.of("type", type, "payload", payload))));
    }

    private static class Barrier implements AutoCloseable {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        Barrier(Harness h) throws Exception {
            h.beforeWrite = () -> {
                entered.countDown();
                try { assertTrue(release.await(3, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
            };
            h.handler.handshake().downlink().send(h.socket, "pending", Map.of());
            assertTrue(entered.await(2, TimeUnit.SECONDS));
        }

        public void close() { release.countDown(); }
    }

    @Test void finalPrecedesReplyEvenAfterRetirement() throws Exception {
        try (var h = new Harness(new Port(), new Provider())) {
            h.hello(true);
            h.send("audio_start", h.audio("a"));
            var st = h.handler.handshake().connection(h.socket);
            try (var barrier = new Barrier(h)) {
                h.provider.recognition.onTurnEstablished();
                h.provider.recognition.onResult("第二个", true);
                h.handler.handleMessage(h.socket, new BinaryMessage(new byte[]{1,2}));
                submit(h, "audio_end", Map.of("sessionId", h.sessionId, "durationMs", 100));
                h.waitFor(() -> h.provider.calls.get() == 1 && st.turns.snapshot().processing() == null);
            }
            GatewayWriteOrderTest.awaitWrites(st.writer);
            assertEquals(List.of("asr_turn_started", "asr_partial", "reply"), h.frames.stream().map(f -> f.path("type").asText())
                    .filter(t -> t.equals("asr_turn_started") || t.equals("asr_partial") || t.equals("reply")).toList());
            var payload = h.frames.stream().filter(f -> f.path("type").asText().equals("asr_partial"))
                    .findFirst().orElseThrow().path("payload");
            assertTrue(payload.path("isFinal").asBoolean());
            assertEquals("第二个", payload.path("text").asText());
            assertEquals("a", payload.path("segmentId").asText());
        }
    }

    @Test void executionReceiptSurvivesText() throws Exception {
        for (boolean interrupt : List.of(false, true)) {
            try (var h = new Harness(new Port(), new Provider())) {
                h.hello(true);
                h.port.eventFuture = new CompletableFuture<>();
                var event = h.event("event1");
                event.putAll(Map.of("event", "EXECUTION_RESULT", "commandId", "cmd1", "result", "STARTED", "baseRevision", 1));
                h.send("dialogue_event", event);
                h.waitFor(() -> h.port.eventFuture.getNumberOfDependents() > 0);
                if (interrupt) {
                    h.provider.result = CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("ok"), ""));
                    h.send("text_request", h.text("b"));
                    h.waitFor(() -> h.count("reply") == 1);
                }
                h.port.eventFuture.complete(new BusinessDialogue.EventResponse(new DialogueEventResult(
                        "event1", "task1", DialogueEventResult.Status.ACCEPTED, "proposal1", 1L), null));
                GatewayWriteOrderTest.awaitWrites(h.handler.handshake().connection(h.socket).writer);
                assertEquals(1, h.count("dialogue_event_result"), "newText=" + interrupt);
                assertEquals("ACCEPTED", h.frames.getLast().path("payload").path("status").asText());
                assertEquals("cmd1", h.port.lastEvent.commandId());
                event.put("commandId", "cmd2");
                h.send("dialogue_event", event);
                h.waitFor(() -> h.count("dialogue_event_result") == 2);
                assertEquals("EVENT_CONFLICT", h.frames.getLast().path("payload").path("status").asText());
            }
        }
    }

    @Test void revocationDropsQueuedRecognition() throws Exception {
        for (String cause : List.of("cancel", "replace", "close")) {
            try (var h = new Harness(new Port(), new Provider())) {
                h.hello(true);
                h.send("audio_start", h.audio("a"));
                var st = h.handler.handshake().connection(h.socket);
                try (var barrier = new Barrier(h)) {
                    h.provider.recognition.onTurnEstablished();
                    h.provider.recognition.onResult("确认导航", true);
                    switch (cause) {
                        case "cancel" -> submit(h, "cancel_turn", Map.of("segmentId", "a"));
                        case "replace" -> submit(h, "text_request", h.text("b"));
                        case "close" -> h.handler.afterConnectionClosed(h.socket, CloseStatus.NORMAL);
                    }
                }
                GatewayWriteOrderTest.awaitWrites(st.writer);
                assertEquals(0, h.count("asr_partial"), cause);
                assertEquals(0, h.count("asr_turn_started"), cause);
            }
        }
    }

    @Test void newTurnBeforeCompletionOrWriteKeepsReceiptOnlyEvenOnRetry() throws Exception {
        for (boolean beforeWrite : List.of(false, true)) {
            try (var h = new Harness(new Port(), new Provider())) {
                h.hello(true);
                h.provider.result = new CompletableFuture<>();
                h.port.eventFuture = new CompletableFuture<>();
                var event = h.event("event1");
                h.send("dialogue_event", event);
                h.waitFor(() -> h.port.eventFuture.getNumberOfDependents() > 0);
                var response = new BusinessDialogue.EventResponse(new DialogueEventResult(
                        "event1", "task1", DialogueEventResult.Status.ACCEPTED, "proposal1", 1L), proposal());
                try (var barrier = new Barrier(h)) {
                    if (beforeWrite) h.port.eventFuture.complete(response);
                    submit(h, "text_request", h.text("b"));
                    if (!beforeWrite) h.port.eventFuture.complete(response);
                }
                GatewayWriteOrderTest.awaitWrites(h.handler.handshake().connection(h.socket).writer);
                assertEquals(1, h.count("dialogue_event_result"));
                assertEquals(0, h.count("reply"));
                h.send("dialogue_event", event);
                h.waitFor(() -> h.count("dialogue_event_result") == 2);
                GatewayWriteOrderTest.awaitWrites(h.handler.handshake().connection(h.socket).writer);
                assertEquals(0, h.count("reply"));
                assertEquals(beforeWrite ? 1 : 0, h.port.stages.get());
            }
        }
    }

    @Test void queuedSelectionIsExplicitlyRejectedButCloseStillRuns() throws Exception {
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var port = new Port() {
            @Override public CompletableFuture<EventResponse> event(SessionContext context, DialogueEvent event) {
                if (event.eventId().startsWith("hold")) {
                    entered.countDown();
                    try { assertTrue(release.await(3, TimeUnit.SECONDS)); }
                    catch (InterruptedException e) { throw new AssertionError(e); }
                }
                return super.event(context, event);
            }
        };
        try (var h = new Harness(port, new Provider())) {
            h.hello(true);
            h.provider.result = new CompletableFuture<>();
            try {
                for (var id : List.of("hold1", "hold2", "queued")) {
                    var select = h.event(id);
                    select.remove("proposalId");
                    select.putAll(Map.of("event", "SELECT", "candidateSetId", "set", "candidateId", "b", "expectationId", "exp"));
                    h.send("dialogue_event", select);
                    if (id.equals("hold2")) assertTrue(entered.await(2, TimeUnit.SECONDS));
                }
                h.send("text_request", h.text("b"));
                var close = h.event("close");
                close.remove("proposalId");
                close.putAll(Map.of("event", "CLOSE", "reason", "USER_CANCELLED"));
                h.send("dialogue_event", close);
                h.waitFor(() -> h.count("dialogue_event_result") == 1);
                assertEquals("close", port.lastEvent.eventId());
            } finally { release.countDown(); }
            h.waitFor(() -> h.count("dialogue_event_result") == 4);
            assertEquals(3, port.events.get());
            assertEquals(1, h.frames.stream().filter(f -> f.toString().contains("queued")
                    && f.toString().contains("STALE_REVISION")).count());
            assertEquals(0, h.count("reply"));
        }
    }

    @Test void mismatchedEventTaskAndRevisionCannotReturnSuccessOrStage() throws Exception {
        for (var invalid : List.of("event", "task", "revision")) {
            try (var h = new Harness(new Port(), new Provider())) {
                h.hello(true);
                var receipt = new DialogueEventResult(invalid.equals("event") ? "other" : "event1",
                        invalid.equals("task") ? "other" : "task1", DialogueEventResult.Status.ACCEPTED,
                        "proposal1", invalid.equals("revision") ? 99L : 1L);
                h.port.eventFuture = CompletableFuture.completedFuture(new BusinessDialogue.EventResponse(receipt, proposal()));
                h.send("dialogue_event", h.event("event1"));
                h.waitFor(() -> h.count("dialogue_event_result") == 1);
                assertEquals("INVALID_REQUEST", h.frames.getLast().path("payload").path("status").asText());
                assertEquals(0, h.port.stages.get());
                assertEquals(0, h.count("reply"));
            }
        }
    }
}
