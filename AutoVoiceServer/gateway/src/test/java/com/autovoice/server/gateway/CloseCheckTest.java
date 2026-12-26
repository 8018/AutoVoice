package com.autovoice.server.gateway;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechStream;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;

import com.autovoice.server.businessdialogue.BusinessDomainPolicy;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.BusinessContext;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEvent;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEventResult;

import com.autovoice.server.businessdialogue.BusinessDialogueService;
import com.autovoice.server.contracts.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.BinaryMessage;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static com.autovoice.server.gateway.GatewayBusinessDialogueTest.*;
import static org.junit.jupiter.api.Assertions.*;

class CloseCheckTest {
    static class Domain extends Port {
        final BusinessDialogueService service = new BusinessDialogueService(List.of(new BusinessDomainPolicy() {
            public String domain() { return "weather"; }
            public boolean accepts(String text) { return true; }
            public CompletableFuture<Optional<Decision>> prepare(Input input,
                    BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback) {
                return CompletableFuture.completedFuture(Optional.of(new Decision(Map.of(), proposal().directive())));
            }
        }));
        boolean commitBeforeBarrier;
        final CountDownLatch entered = new CountDownLatch(1);
        final CompletableFuture<Void> release = new CompletableFuture<>();
        public SessionContext connect(SessionContext ctx, String id) { return service.connect(ctx, id); }
        public void disconnect(SessionContext ctx) { service.disconnect(ctx); }
        public InputStatus validateInput(SessionContext ctx, BusinessContext input) {
            return service.validateInput(ctx, input);
        }
        public CompletableFuture<EventResponse> event(SessionContext ctx, DialogueEvent e) {
            var committed = commitBeforeBarrier ? service.event(ctx, e) : null;
            entered.countDown();
            release.orTimeout(5, TimeUnit.SECONDS).join();
            return committed != null ? committed : service.event(ctx, e);
        }
        BusinessContext adopt(SessionContext ctx, String id) {
            var p = service.complete(ctx.withAttr(ATTR_CONTEXT, null), "city", (c,t) -> CompletableFuture.failedFuture(new AssertionError()))
                    .join().dialogue();
            assertTrue(service.stage(ctx, p));
            var event = new DialogueEvent(ctx.sessionId(), id, DialogueEvent.Type.ADOPT_PROPOSAL,
                    p.businessTaskId(), 0, p.proposalId(), null, null, null, null, null, null, null);
            assertEquals(DialogueEventResult.Status.ACCEPTED, service.event(ctx, event).join().receipt().status());
            return new BusinessContext(p.businessTaskId(), 1, p.expectationId());
        }
    }

    static class Capture extends Provider {
        final Map<String,AtomicInteger> cancellations = new ConcurrentHashMap<>();
        public OnlineSpeechStream openStream(SessionContext ctx, String uid, OnlineAudioSink out, OnlineAsrSink asr) {
            var count = new AtomicInteger();
            cancellations.put(uid, count);
            return new OnlineSpeechStream() {
                public void append(byte[] pcm) {}
                public CompletableFuture<OnlineSpeechResult> finish() { throw new AssertionError(); }
                public void cancel() { count.incrementAndGet(); }
            };
        }
    }

    static class Check extends Harness {
        final Domain domain;
        final Capture captures;
        final GatewayConnection state;
        final BusinessContext task;
        Check() throws Exception {
            super(new Domain(), new Capture());
            domain = (Domain) port;
            captures = (Capture) provider;
            hello(true);
            state = handler.handshake().connection(socket);
            task = domain.adopt(state.ctx, "adopt");
            start("first", task);
        }
        void start(String id, BusinessContext input) throws Exception {
            var audio = audio(id);
            audio.put("businessContext", input);
            send("audio_start", audio);
            handler.handleMessage(socket, new BinaryMessage(new byte[]{1,2}));
            assertNotNull(captures.cancellations.get(id));
        }
        void submit(String id, long revision) throws Exception {
            send("dialogue_event", Map.of("sessionId", sessionId, "eventId", id, "event", "CLOSE",
                    "businessTaskId", task.businessTaskId(), "baseRevision", revision, "reason", "USER_CANCELLED"));
            assertTrue(domain.entered.await(2, TimeUnit.SECONDS));
        }
        void receipt(int number, String status) throws Exception {
            domain.release.complete(null);
            waitFor(() -> count("dialogue_event_result") == number);
            var frame = frames.stream().filter(f -> f.path("type").asText().equals("dialogue_event_result"))
                    .toList().getLast();
            assertEquals(status, frame.at("/payload/status").asText());
            assertEquals(task.businessTaskId(), frame.at("/payload/businessTaskId").asText());
        }
        int cancelled(String id) { return captures.cancellations.get(id).get(); }
        public void close() { domain.release.complete(null); super.close(); }
    }

    @Test void conflictingClosePreservesLiveInput() throws Exception {
        try (var h = new Check()) {
            h.submit("adopt", 1);
            h.receipt(1, "EVENT_CONFLICT");
            assertEquals(BusinessDialogue.InputStatus.ACCEPTED, h.domain.validateInput(h.state.ctx, h.task));
            assertEquals(0, h.cancelled("first"));
            assertNotNull(h.state.capture);
        }
    }

    @Test void alreadyClosedTaskCannotCancelStillLiveCapture() throws Exception {
        try (var h = new Check()) {
            h.domain.adopt(h.state.ctx, "next");
            h.submit("again", 1);
            h.receipt(1, "TASK_CLOSED");
            assertEquals(0, h.cancelled("first"));
        }
    }

    @Test void missingTaskCloseDoesNotDiscardUnstagedDraft() {
        var service = new Domain().service;
        var ctx = service.connect(new SessionContext("sid", "zh-CN", Map.of()), "conn");
        var p = service.complete(ctx, "city", (c,t) -> CompletableFuture.failedFuture(new AssertionError()))
                .join().dialogue();
        var close = new DialogueEvent("sid", "close", DialogueEvent.Type.CLOSE, p.businessTaskId(),
                0, null, null, null, null, null, "USER_CANCELLED", null, null);
        assertEquals(DialogueEventResult.Status.CONTEXT_MISSING, service.event(ctx, close).join().receipt().status());
        assertTrue(service.stage(ctx, p));
    }

    @Test void rebindBeforeDeliveryDropsOldDecision() throws Exception {
        try (var h = new Check()) {
            h.domain.commitBeforeBarrier = true;
            h.submit("close", 1);
            assertEquals(BusinessDialogue.InputStatus.TASK_CLOSED, h.domain.validateInput(h.state.ctx, h.task));
            h.state.ctx = h.domain.connect(h.state.ctx, "rebound");
            h.start("second", h.domain.adopt(h.state.ctx, "next"));
            h.domain.release.complete(null);
            h.waitFor(() -> h.state.dialoguePending.get() == 0);
            GatewayWriteOrderTest.awaitWrites(h.state.writer);
            assertEquals(0, h.count("dialogue_event_result"));
            assertEquals(0, h.cancelled("second"));
        }
    }

    @Test void oldRevisionClosesOnce() throws Exception { accepted(0); }
    @Test void currentRevisionClosesOnce() throws Exception { accepted(1); }
    private void accepted(long revision) throws Exception {
        try (var h = new Check()) {
            h.submit("close", revision);
            assertEquals(0, h.cancelled("first"));
            h.receipt(1, "ACCEPTED");
            assertEquals(BusinessDialogue.InputStatus.TASK_CLOSED, h.domain.validateInput(h.state.ctx, h.task));
            assertEquals(1, h.cancelled("first"));
            assertNull(h.state.capture);
            h.start("other", h.domain.adopt(h.state.ctx, "next"));
            h.submit("close", revision);
            h.receipt(2, "ACCEPTED");
            h.submit("again", revision);
            h.receipt(3, "TASK_CLOSED");
            assertEquals(1, h.cancelled("first"));
            assertEquals(0, h.cancelled("other"));
        }
    }

    @Test void replacementDuringDecisionKeepsItsStreamEvenForSameTask() throws Exception {
        try (var h = new Check()) {
            h.submit("close", 0);
            h.start("second", h.task);
            h.receipt(1, "ACCEPTED");
            assertEquals(1, h.cancelled("first"));
            assertEquals(0, h.cancelled("second"));
            h.submit("close", 0);
            h.receipt(2, "ACCEPTED");
            assertEquals(0, h.cancelled("second"));
        }
    }
}
