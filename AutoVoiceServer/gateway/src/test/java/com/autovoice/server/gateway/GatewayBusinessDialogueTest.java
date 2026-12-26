package com.autovoice.server.gateway;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.DialogueProposal;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechStream;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;

import com.autovoice.server.businesscatalog.NavigationRoutePreview;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.OnlineTextProvider;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.BusinessContext;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEvent;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEventResult;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder;
import com.autovoice.server.nlu.*;
import com.autovoice.server.session.SessionRegistry;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.*;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BiFunction;
import static org.junit.jupiter.api.Assertions.*;

/** DM01/02/05/07/08/10: real handler boundaries, stubbed external dialogue/provider ports only. */
class GatewayBusinessDialogueTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static DialogueProposal proposal() {
        return new DialogueProposal("task1",0,1,"proposal1","expect1","weather",System.currentTimeMillis()+60000,
                new DialogueProposal.AskInfo("去哪里","destination",DialogueProposal.AnswerType.PLACE,DialogueProposal.Completion.RETURN_TO_CLOUD));
    }
    @Test void sanitizesAbortedAudioCallback() throws Exception {
        try (var h = new Harness(new Port(), new Provider() {
            @Override public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx,
                    String uid, OnlineAudioSink stream, OnlineAsrSink asr) {
                asr.onResult("hello", true);
                stream.onError(new CompletionException(new IllegalStateException("markerProof markerAuth")));
                return result;
            }
        })) {
            h.provider.result = new CompletableFuture<>();
            h.hello(true);
            h.send("audio_start", h.audio("a1"));
            h.handler.handleMessage(h.socket, new BinaryMessage(new byte[]{1,2}));
            h.send("audio_end", Map.of("sessionId", h.sessionId, "durationMs", 100));
            h.waitFor(() -> h.count("error") == 1);
            assertTrue(h.frames.toString().contains("ONLINE_STREAM_ABORTED"));
            assertFalse(h.frames.toString().contains("marker"));
        }
    }

    @Test void sanitizesFailedTextCallbackAndClientError() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(GatewayTurnCoordinator.class);
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try (var h = new Harness(new Port(), new Provider() {
            @Override public CompletableFuture<OnlineSpeechResult> processText(String text, SessionContext ctx, String uid) {
                throw new CompletionException(new IllegalStateException(
                        text + " markerAnswer markerAuth markerInvite markerToken markerProof markerTool"));
            }
        })) {
            h.hello(true);
            var request = h.text("t1");
            request.put("text", "markerQuestion");
            h.send("text_request", request);
            h.waitFor(() -> h.count("error") == 1);
            assertTrue(h.frames.toString().contains("TEXT_PROCESS_FAILED"));
            assertFalse(h.frames.toString().contains("marker"));
            assertFalse(logs.list.isEmpty());
            for (var event : logs.list) {
                assertFalse(event.getFormattedMessage().contains("marker"));
                assertNull(event.getThrowableProxy());
            }
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test void turnContextIsNegotiatedBoundAndFrozenPerRequest() throws Exception {
        try (var h = new Harness(new Port(), new Provider())) {
            h.send("hello", Map.of("client", "android", "protocolVersion", "1.2",
                    "capabilities", List.of("turn_context_v1", "navigation_edit_v1")));
            var ready = h.frames.getFirst().path("payload");
            assertTrue(ready.path("capabilities").toString().contains("turn_context_v1"));
            assertFalse(ready.path("capabilities").toString().contains("navigation_edit_v1"));
            h.sessionId = ready.path("sessionId").asText();
            var snapshot = Map.of("turnId", "a1", "domains", Map.of(), "history", List.of());
            var audio = h.audio("a1");
            audio.put("turnContext", snapshot);
            h.send("audio_start", audio);
            var frozen = h.provider.context;
            assertNotNull(frozen.attrs().get("turnContext"));
            var text = h.text("t1");
            text.put("turnContext", snapshot);
            h.send("text_request", text);
            assertEquals(1, h.count("error"));
            assertEquals(0, h.provider.calls.get());
            h.send("audio_start", h.audio("a2"));
            assertNull(h.provider.context.attrs().get("turnContext"));
            text.put("turnContext", Map.of("turnId", "t1", "domains", Map.of(), "history", List.of()));
            h.provider.result = CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("收到"), ""));
            h.send("text_request", text);
            h.waitFor(() -> h.count("reply") == 1);
            assertNotNull(h.provider.context.attrs().get("turnContext"));
            assertNotEquals(frozen.attrs().get("turnContext"), h.provider.context.attrs().get("turnContext"));
        }
    }

    @Test void legacyConnectionRejectsUnnegotiatedContext() throws Exception {
        try (var h = new Harness(new Port(), new Provider())) {
            h.hello(false);
            var audio = h.audio("a1");
            audio.put("turnContext", Map.of("turnId", "a1", "domains", Map.of(), "history", List.of()));
            h.send("audio_start", audio);
            assertEquals(1, h.count("error"));
            assertEquals(0, h.provider.opened.get());
        }
    }

    static class Port implements BusinessDialogue {
        final AtomicInteger connects=new AtomicInteger(), disconnects=new AtomicInteger(), stages=new AtomicInteger(), events=new AtomicInteger();
        volatile InputStatus status=InputStatus.ACCEPTED;
        volatile boolean available=true, allowStage=true;
        volatile SessionContext input;
        volatile CompletableFuture<EventResponse> eventFuture;
        volatile DialogueEvent lastEvent;
        public boolean available(){return available;}
        public SessionContext connect(SessionContext ctx,String connection){connects.incrementAndGet();return ctx.withAttr(ATTR_CONNECTION,connection);}
        public void disconnect(SessionContext ctx){disconnects.incrementAndGet();}
        public CompletableFuture<Reply> complete(SessionContext ctx,String text,BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback){return fallback.apply(ctx,text);}
        public boolean stage(SessionContext ctx,DialogueProposal p){stages.incrementAndGet();return allowStage;}
        public InputStatus validateInput(SessionContext ctx,BusinessContext business){input=ctx.withAttr(ATTR_CONTEXT,business);return status;}
        public CompletableFuture<EventResponse> event(SessionContext ctx,DialogueEvent e){lastEvent=e;events.incrementAndGet();return eventFuture==null?CompletableFuture.completedFuture(new EventResponse(new DialogueEventResult(e.eventId(),e.businessTaskId(),DialogueEventResult.Status.ACCEPTED,e.proposalId(),1L),null)):eventFuture;}
    }
    static class Provider implements OnlineSpeechProvider, OnlineTextProvider {
        final AtomicInteger opened=new AtomicInteger(), calls=new AtomicInteger();
        volatile SessionContext context;
        volatile CompletableFuture<OnlineSpeechResult> result=CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofDialogue(proposal()),"去哪里"));
        public String id(){return "dialogue-runtime-test";}
        volatile OnlineAsrSink recognition;
        public OnlineSpeechStream openStream(SessionContext ctx,String uid,OnlineAudioSink sink,OnlineAsrSink asr){opened.incrementAndGet();context=ctx;recognition=asr;return null;}
        public CompletableFuture<OnlineSpeechResult> process(byte[] pcm,SessionContext ctx,String uid){calls.incrementAndGet();context=ctx;return result;}
        public CompletableFuture<OnlineSpeechResult> processText(String text,SessionContext ctx,String uid){calls.incrementAndGet();context=ctx;return result;}
    }
    static class Harness implements AutoCloseable {
        final Port port; final Provider provider; final VoiceGatewayHandler handler;
        final List<JsonNode> frames=new CopyOnWriteArrayList<>(); final AtomicBoolean open=new AtomicBoolean(true);
        volatile Runnable beforeWrite = () -> {};
        final WebSocketSession socket;
        String sessionId;
        Harness(Port port,Provider provider) throws Exception {
            this.port=port;this.provider=provider;
            handler=new VoiceGatewayHandler(provider,(text,ctx)->Reply.ofAudio("audio/wav",new byte[]{1}),
                    NluService.NONE,new SessionRegistry(),GatewayOptions.builder()
                            .safetyTimeoutMs(1000).asrFailWaitMs(50).nluGraceMs(10)
                            .maxAudioBytes(1920000).recorder(NoopTelemetryRecorder.INSTANCE)
                            .connectionQuota(new ConnectionQuota(8)).helloDeadlineMs(10000).drainTimeoutMs(30000)
                            .routePreview(NavigationRoutePreview.NONE).businessDialogue(port)
                            .newsEnabled(false).build());
            socket=(WebSocketSession)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{WebSocketSession.class},(proxy,method,a)->switch(method.getName()){
                case "getId" -> "socket1"; case "isOpen" -> open.get();case "hashCode" -> System.identityHashCode(proxy);case "equals" -> proxy==a[0];
                case "getAttributes" -> new HashMap<>();case "getTextMessageSizeLimit","getBinaryMessageSizeLimit" -> 1000000;
                case "sendMessage" -> {beforeWrite.run();if(a[0] instanceof TextMessage m)frames.add(JSON.readTree(m.getPayload()));yield null;}
                case "close" -> {open.set(false);yield null;}default -> null;
            });
            handler.afterConnectionEstablished(socket);
        }
        void hello(boolean capable)throws Exception {send("hello",Map.of("client","android","protocolVersion","1.2","capabilities",capable?List.of(BusinessDialogue.CAPABILITY):List.of()));sessionId=frames.stream().filter(f->f.path("type").asText().equals("ready")).findFirst().orElseThrow().path("payload").path("sessionId").asText();}
        void send(String type,Object payload)throws Exception{
            handler.handleMessage(socket,new TextMessage(JSON.writeValueAsString(Map.of("type",type,"payload",payload))));
            var st = handler.handshake().connection(socket);
            if (st != null) GatewayWriteOrderTest.awaitWrites(st.writer);
        }
        Map<String,Object> audio(String id){return new LinkedHashMap<>(Map.of("sessionId",sessionId,"sampleRate",16000,"channels",1,"encoding","pcm_s16le","segmentId",id,"utteranceId",id));}
        Map<String,Object> text(String id){return new LinkedHashMap<>(Map.of("sessionId",sessionId,"requestId",id,"segmentId",id,"utteranceId",id,"text","导航","language","zh-CN","inputSource","text","contextVersion",1,"context",Map.of()));}
        Map<String,Object> event(String id){return new LinkedHashMap<>(Map.of("sessionId",sessionId,"eventId",id,"event","ADOPT_PROPOSAL","businessTaskId","task1","baseRevision",0,"proposalId","proposal1"));}
        long count(String type){return frames.stream().filter(f->type.equals(f.path("type").asText())).count();}
        void waitFor(java.util.function.BooleanSupplier condition)throws Exception{long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);while(!condition.getAsBoolean() && System.nanoTime()<until)Thread.sleep(5);assertTrue(condition.getAsBoolean(),frames.stream().map(f->f.path("type").asText()).toList().toString());}
        public void close(){handler.close();}
    }
    static Map<String,Object> context(){return Map.of("businessTaskId","task1","businessRevision",1,"expectationId","expect1");}
    @Test void scopedAudioMustNotSilentlyUseLegacyConnectionMemory() throws Exception {
        try (var h = new Harness(new Port(), new Provider())) {
            h.hello(false);
            var audio = h.audio("record-passenger");
            audio.put("conversationId", "passenger");
            audio.put("requestId", "passenger-request");
            h.send("audio_start", audio);
            assertEquals(0, h.provider.opened.get(), "A scoped request requires negotiated isolation");
            assertEquals(1, h.count("error"));
        }
    }

    @Test void newLogicalConversationOnSameSocketGetsIndependentProviderSession() throws Exception {
        try (var h = new Harness(new Port(), new Provider())) {
            h.send("hello", Map.of("client", "android", "protocolVersion", "1.2",
                    "capabilities", List.of("conversation_scope_v1")));
            h.sessionId = h.frames.getFirst().path("payload").path("sessionId").asText();
            var missing = h.audio("missing");
            h.send("audio_start", missing);
            assertEquals(0, h.provider.opened.get(), "Missing conversationId must not select the last conversation");
            var providerSessions = new ArrayList<String>();
            for (String record : List.of("driver-1", "driver-2", "passenger-1")) {
                var audio = h.audio(record);
                audio.put("conversationId", record.split("-")[0]);
                audio.put("requestId", record);
                h.send("audio_start", audio);
                providerSessions.add(h.provider.context.sessionId());
            }
            assertEquals(providerSessions.get(0), providerSessions.get(1));
            assertNotEquals(providerSessions.get(1), providerSessions.get(2));
        }
    }
    @Test void scopedTextReplyEchoesLogicalConversationAndOriginalRequest() throws Exception {
        try (var h = new Harness(new Port(), new Provider())) {
            h.provider.result = CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("收到"), ""));
            h.send("hello", Map.of("client", "android", "protocolVersion", "1.2",
                    "capabilities", List.of("conversation_scope_v1")));
            h.sessionId = h.frames.getFirst().path("payload").path("sessionId").asText();
            var text = h.text("req-passenger");
            text.put("conversationId", "passenger");
            h.send("text_request", text);
            h.waitFor(() -> h.count("reply") == 1);
            var reply = h.frames.stream().filter(f -> "reply".equals(f.path("type").asText()))
                    .findFirst().orElseThrow().path("payload");
            assertEquals("passenger", reply.path("conversationId").asText());
            assertEquals("req-passenger", reply.path("requestId").asText());
        }
    }

    @Test void scopedStreamingRecognitionKeepsTheAudioRequestIdentity() throws Exception {
        try (var h = new Harness(new Port(), new Provider())) {
            h.send("hello", Map.of("client","android","protocolVersion","1.2",
                    "capabilities",List.of("conversation_scope_v1")));
            h.sessionId = h.frames.getFirst().path("payload").path("sessionId").asText();
            var audio = h.audio("record-2");
            audio.put("conversationId", "passenger");
            audio.put("requestId", "recognition-2");
            h.send("audio_start", audio);
            var recognition = h.provider.recognition;
            recognition.onTurnEstablished();
            recognition.onResult("打开", false);
            recognition.onResult("", false);
            recognition.onResult("打开车窗", true);
            h.waitFor(() -> h.count("asr_partial") == 3);
            assertEquals(1, h.count("asr_turn_started"));
            var revisions = h.frames.stream().filter(f -> "asr_partial".equals(f.path("type").asText()))
                    .map(f -> f.path("payload").path("text").textValue()).toList();
            assertEquals(List.of("打开", "", "打开车窗"), revisions);
            for (var frame : h.frames) {
                if (!frame.path("type").asText().startsWith("asr_")) continue;
                var payload = frame.path("payload");
                assertEquals("passenger", payload.path("conversationId").asText());
                assertEquals("recognition-2", payload.path("requestId").asText());
                assertEquals("record-2", payload.path("segmentId").asText());
            }
        }
    }

    @Test void replacedConversationCannotSendTaskEventsToNewBusinessRuntime() throws Exception {
        try (var h = new Harness(new Port(), new Provider())) {
            h.send("hello", Map.of("client","android","protocolVersion","1.2",
                    "capabilities",List.of("conversation_scope_v1", BusinessDialogue.CAPABILITY)));
            h.sessionId = h.frames.getFirst().path("payload").path("sessionId").asText();
            for (String zone : List.of("driver", "passenger")) {
                var input = h.audio(zone);
                input.put("conversationId", zone);
                input.put("requestId", zone);
                h.send("audio_start", input);
            }
            var late = h.event("old-event");
            late.put("conversationId", "driver");
            h.send("dialogue_event", late);
            var current = h.event("current-event");
            current.put("conversationId", "passenger");
            h.send("dialogue_event", current);
            h.waitFor(() -> h.frames.stream().anyMatch(f -> "current-event".equals(
                    f.path("payload").path("inReplyToEventId").asText())));
            assertEquals(1, h.port.events.get());
            assertEquals(h.provider.context.sessionId(), h.port.lastEvent.sessionId());
            var receipt = h.frames.stream().filter(f -> "current-event".equals(
                    f.path("payload").path("inReplyToEventId").asText())).findFirst().orElseThrow();
            assertEquals("passenger", receipt.path("payload").path("conversationId").asText());
            h.port.status = BusinessDialogue.InputStatus.CONTEXT_MISSING;
            var invalid = h.text("stale-context");
            invalid.put("conversationId", "passenger");
            invalid.put("businessContext", context());
            h.send("text_request", invalid);
            var rejected = h.frames.getLast().path("payload");
            assertEquals("CONTEXT_MISSING", rejected.path("code").asText());
            assertEquals("passenger", rejected.path("conversationId").asText());
            assertEquals("stale-context", rejected.path("requestId").asText());
        }
    }

    @Test void capabilityRequiresBothPeersAndAvailablePort() throws Exception {
        for(boolean client:List.of(false,true))for(boolean available:List.of(false,true)){
            var port=new Port();port.available=available;
            try(var h=new Harness(port,new Provider())){h.hello(client);assertEquals(client&&available?1:0,port.connects.get());assertEquals(client&&available,h.frames.getFirst().path("payload").path("capabilities").toString().contains(BusinessDialogue.CAPABILITY));}
        }
    }
    @Test void orderedTripCapabilityIsNeverNegotiated() throws Exception {
        for(boolean ordered:List.of(false,true))try(var h=new Harness(new Port(),new Provider())) {
            h.send("hello",Map.of("client","android","protocolVersion","1.2","capabilities",ordered?List.of(BusinessDialogue.CAPABILITY,"navigation_ordered_trip_v1"):List.of(BusinessDialogue.CAPABILITY)));
            h.sessionId=h.frames.getFirst().path("payload").path("sessionId").asText();
            assertFalse(h.frames.getFirst().path("payload").path("capabilities").toString().contains("navigation_ordered_trip_v1"));
            h.send("audio_start",h.audio("a1"));assertFalse(h.provider.context.attrs().containsKey("navigation_ordered_trip_v1"));
            h.send("hello",Map.of("client","android","protocolVersion","1.2","capabilities",ordered?List.of(BusinessDialogue.CAPABILITY):List.of(BusinessDialogue.CAPABILITY,"navigation_ordered_trip_v1")));
            h.send("audio_start",h.audio("a2"));assertFalse(h.provider.context.attrs().containsKey("navigation_ordered_trip_v1"));
        }
    }
    @Test void unnegotiatedOrExpiredBusinessContextNeverStartsCaptureOrText() throws Exception {
        for(boolean negotiated:List.of(false,true))try(var h=new Harness(new Port(),new Provider())){
            h.port.status=BusinessDialogue.InputStatus.EXPIRED;h.hello(negotiated);
            var audio=h.audio("a1");audio.put("businessContext",context());h.send("audio_start",audio);
            var text=h.text("t1");text.put("businessContext",context());h.send("text_request",text);
            assertEquals(0,h.provider.opened.get());assertEquals(0,h.provider.calls.get());assertEquals(2,h.count("error"));
        }
    }
    @Test void inputContextIsFrozenAndAbsenceClearsPriorBusinessSnapshot() throws Exception {
        try(var h=new Harness(new Port(),new Provider())){h.hello(true);var audio=h.audio("a1");audio.put("businessContext",context());h.send("audio_start",audio);
            assertEquals(new BusinessContext("task1",1,"expect1"),h.provider.context.attrs().get(BusinessDialogue.ATTR_CONTEXT));
            h.send("audio_start",h.audio("a2"));assertNull(h.provider.context.attrs().get(BusinessDialogue.ATTR_CONTEXT));}
    }
    @Test void proposalIsStagedAfterOutputAdmissionAndFailedStageSendsNothing() throws Exception {
        for(boolean allow:List.of(false,true))try(var h=new Harness(new Port(),new Provider())){h.port.allowStage=allow;h.hello(true);h.send("text_request",h.text("t1"));h.waitFor(()->h.port.stages.get()==1);if(allow)h.waitFor(()->h.count("reply")==1);else assertEquals(0,h.count("reply"));}
    }
    @Test void cancelledOrDisconnectedTurnsNeverStageLateProposal() throws Exception {
        for(boolean disconnect:List.of(false,true))try(var h=new Harness(new Port(),new Provider())){
            h.provider.result=new CompletableFuture<>();h.hello(true);h.send("text_request",h.text("t1"));h.waitFor(()->h.provider.calls.get()==1);
            if(disconnect)h.handler.afterConnectionClosed(h.socket,CloseStatus.NORMAL);else h.send("cancel_turn",Map.of("segmentId","t1"));
            h.provider.result.complete(new OnlineSpeechResult(Reply.ofDialogue(proposal()),""));Thread.sleep(30);
            assertEquals(0,h.port.stages.get());assertEquals(0,h.count("reply"));if(disconnect)assertEquals(1,h.port.disconnects.get());
        }
    }
    @Test void controlEventBypassesLongSpeechAndEventProposalHasNoSpeechIdentity() throws Exception {
        try(var h=new Harness(new Port(),new Provider())){
            h.provider.result=new CompletableFuture<>();h.hello(true);h.send("text_request",h.text("t1"));h.waitFor(()->h.provider.calls.get()==1);
            h.port.eventFuture=CompletableFuture.completedFuture(new BusinessDialogue.EventResponse(new DialogueEventResult("ev1","task1",DialogueEventResult.Status.ACCEPTED,"proposal1",1L),proposal()));
            h.send("dialogue_event",h.event("ev1"));h.waitFor(()->h.count("dialogue_event_result")==1 && h.count("reply")==1);
            var reply=h.frames.stream().filter(f->f.path("type").asText().equals("reply")).findFirst().orElseThrow().path("payload");
            assertEquals("ev1",reply.path("inReplyToEventId").asText());assertFalse(reply.has("segmentId"));assertFalse(reply.has("requestId"));assertFalse(reply.has("asrText"));assertEquals(1,h.port.stages.get());
        }
    }
    @Test void eventChecksSessionAndDisconnectDropsLateCompletion() throws Exception {
        try(var h=new Harness(new Port(),new Provider())){h.hello(true);var wrong=h.event("wrong");wrong.put("sessionId","another");h.send("dialogue_event",wrong);assertEquals(0,h.port.events.get());
            h.port.eventFuture=new CompletableFuture<>();h.send("dialogue_event",h.event("ev1"));h.waitFor(()->h.port.events.get()==1);h.handler.afterConnectionClosed(h.socket,CloseStatus.NORMAL);
            h.port.eventFuture.complete(new BusinessDialogue.EventResponse(new DialogueEventResult("ev1","task1",DialogueEventResult.Status.ACCEPTED,"proposal1",1L),proposal()));Thread.sleep(30);assertEquals(0,h.port.stages.get());assertEquals(0,h.count("reply"));}
    }
    @Test void matchingCloseReleasesProcessingAndRejectsLateStage() throws Exception {
        try (var h = new Harness(new Port(), new Provider())) {
            h.provider.result = new CompletableFuture<>();
            h.hello(true);
            var input = h.text("t1");
            input.put("businessContext", context());
            h.send("text_request", input);
            h.waitFor(() -> h.provider.calls.get() == 1);
            var state = h.handler.handshake().connection(h.socket);
            var ref = state.turns.snapshot().processing();
            h.send("dialogue_event", Map.of("sessionId", h.sessionId, "eventId", "close1", "event", "CLOSE",
                    "businessTaskId", "task1", "baseRevision", 1, "reason", "USER_CANCELLED"));
            h.waitFor(() -> h.count("dialogue_event_result") == 1);
            assertNull(state.turns.snapshot().processing());
            assertFalse(state.owners.get(ref).permit().allowsOutput());
            h.provider.result.complete(new OnlineSpeechResult(Reply.ofDialogue(proposal()), ""));
            state.connExecutor.submit(() -> {}).get(2, TimeUnit.SECONDS);
            assertEquals(0, h.port.stages.get());
            assertEquals(0, h.count("reply"));
        }
    }

    @Test void closeOfDifferentTaskDoesNotCancelCurrentTurn() throws Exception {
        try(var h=new Harness(new Port(),new Provider())){
            h.provider.result=new CompletableFuture<>();h.hello(true);var input=h.text("t1");input.put("businessContext",context());h.send("text_request",input);h.waitFor(()->h.provider.calls.get()==1);
            h.send("dialogue_event",Map.of("sessionId",h.sessionId,"eventId","close1","event","CLOSE","businessTaskId","olderTask","baseRevision",0,"reason","USER_CANCELLED"));h.waitFor(()->h.port.events.get()==1);
            h.provider.result.complete(new OnlineSpeechResult(Reply.ofDialogue(proposal()),""));h.waitFor(()->h.count("reply")==1);assertEquals(1,h.port.stages.get());
        }
    }
    @Test void retiredNavigationCannotCloseBusinessContext() throws Exception {
        try(var h=new Harness(new Port(),new Provider())){
            h.provider.result=CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofAction(Intent.of("1.0","navigation","navigate",Map.of(),1,"test",null),"导航"),""));
            h.hello(true);var input=h.text("t1");input.put("businessContext",context());h.send("text_request",input);h.waitFor(()->h.count("reply")==1);
            assertNull(h.port.lastEvent);
            var frame=h.frames.stream().filter(f->f.path("type").asText().equals("reply")).findFirst().orElseThrow();
            assertEquals("text",frame.at("/payload/kind").asText());
            assertFalse(frame.path("payload").has("intent"));
        }
    }
    @Test void speechHandlerStagesTypedReplyWithoutLegacyAction() throws Exception {
        try(var h=new Harness(new Port(),new Provider())){h.hello(true);h.send("audio_start",h.audio("a1"));
            h.handler.handleMessage(h.socket,new BinaryMessage(new byte[]{1,2}));h.send("audio_end",Map.of("sessionId",h.sessionId,"durationMs",100));h.waitFor(()->h.count("reply")==1);
            assertEquals(1,h.port.stages.get());var reply=h.frames.stream().filter(f->f.path("type").asText().equals("reply")).findFirst().orElseThrow().path("payload");
            assertEquals("dialogue",reply.path("kind").asText());assertEquals("a1",reply.path("segmentId").asText());assertFalse(reply.has("intent"));}
    }
    @Test void retryHelloDoesNotReconnectDialogueOrChangeNegotiatedCapabilities() throws Exception {
        try(var h=new Harness(new Port(),new Provider())){h.hello(true);h.hello(false);assertEquals(1,h.port.connects.get());assertTrue(h.frames.getLast().path("payload").path("capabilities").toString().contains(BusinessDialogue.CAPABILITY));}
    }
    @Test void teardownAccountingDoesNotWaitForBlockingDialogueStage() throws Exception {
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var port=new Port(){@Override public boolean stage(SessionContext ctx,DialogueProposal p){entered.countDown();try{release.await(5,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}return false;}};
        try(var h=new Harness(port,new Provider())){h.hello(true);h.send("text_request",h.text("t1"));assertTrue(entered.await(1,TimeUnit.SECONDS));
            var closing=CompletableFuture.runAsync(()->h.handler.afterConnectionClosed(h.socket,CloseStatus.NORMAL));
            try { h.waitFor(()->port.disconnects.get()==1); }
            finally{release.countDown();closing.get(2,TimeUnit.SECONDS);}
        }
    }
}
