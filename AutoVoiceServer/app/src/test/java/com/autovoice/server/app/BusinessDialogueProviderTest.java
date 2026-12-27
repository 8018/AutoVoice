package com.autovoice.server.app;

import com.autovoice.server.speechqwenomni.BusinessSpeechDelegate;
import com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProvider;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.contracts.asr.StreamingAsrProvider;
import com.autovoice.server.contracts.asr.StreamingAsrSession;
import com.autovoice.server.contracts.asr.AsrProvider;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.contracts.dialogue.DialogueProposal;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;

import com.autovoice.server.businesscatalog.context.LocationContextEnricher;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.BusinessContext;

import com.autovoice.server.businesscatalog.TravelGuideProvider;
import com.autovoice.server.contracts.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BiFunction;
import static org.junit.jupiter.api.Assertions.*;

class BusinessDialogueProviderTest {
    private final AtomicInteger models=new AtomicInteger();
    private final List<SessionContext> inputs=new CopyOnWriteArrayList<>();
    private final SessionContext ctx=new SessionContext("s","zh-CN",Map.of(BusinessDialogue.ATTR_CONTEXT,new BusinessContext("task",1,"expectation")));
    private final DialogueProposal proposal=new DialogueProposal("task",1,2,"proposal","expectation","navigation",9999999999999L,
        new DialogueProposal.AskInfo("去哪里","destination",DialogueProposal.AnswerType.PLACE,DialogueProposal.Completion.RETURN_TO_CLOUD));
    private final AsrProvider asr=(pcm,context)->"帮我导航";
    private final LlmProvider llm=(text,context)->{models.incrementAndGet();return CompletableFuture.completedFuture(Reply.ofText(text));};
    private BusinessDialogue port(CompletableFuture<Reply> response,boolean fallback) {
        return (BusinessDialogue)java.lang.reflect.Proxy.newProxyInstance(BusinessDialogue.class.getClassLoader(),new Class[]{BusinessDialogue.class},(proxy,method,args)->{
            if(method.getName().equals("complete")) {
                inputs.add((SessionContext)args[0]);
                if(fallback) return ((BiFunction<SessionContext,String,CompletableFuture<Reply>>)args[2]).apply((SessionContext)args[0],(String)args[1]);
                return response;
            }
            if(method.getName().equals("available")) return true;
            throw new AssertionError("unexpected port call: "+method.getName());
        });
    }
    @Test void textAndSpeechUseSameBusinessPortWithFixedContextAndNoModelFallback() throws Exception {
        var port=port(CompletableFuture.completedFuture(Reply.ofDialogue(proposal)),false);
        var provider=provider(port);
        try {
            assertEquals(proposal,provider.processText("帮我导航",ctx,"text").get(2,TimeUnit.SECONDS).reply().dialogue());
            assertEquals(proposal,provider.process(new byte[]{1},ctx,"speech").get(2,TimeUnit.SECONDS).reply().dialogue());
            assertEquals(List.of(ctx,ctx),inputs); assertEquals(0,models.get());
        } finally { provider.close(); }
    }
    @Test void unhandledBusinessInputFallsThroughOnce() throws Exception {
        var port=port(null,true); var provider=provider(port);
        try { assertEquals("天气",provider.processText("天气",ctx,"text").get(2,TimeUnit.SECONDS).reply().text());
            assertEquals(1,inputs.size());assertEquals(1,models.get());
        } finally { provider.close(); }
    }
    @Test void cancellingTextCancelsBusinessPreparation() {
        var pending=new CompletableFuture<Reply>();var port=port(pending,false);var provider=provider(port);
        try {var request=provider.processText("帮我导航",ctx,"text");assertFalse(request.isDone());request.cancel(true);assertTrue(pending.isCancelled());}
        finally { provider.close(); }
    }

    private HybridBusinessChatSpeechProvider provider(BusinessDialogue port) {
        var classic = new ClassicOnlineSpeechProvider(asr, llm, TravelGuideProvider.NONE,
                LocationContextEnricher.NONE, port);
        return new HybridBusinessChatSpeechProvider(asr,
                BusinessSpeechDelegate.bind(classic, classic::completeBusinessText), null);
    }

    @Test void allBusinessEntriesEnrichBeforeContinuationModelAndSecondaryPlanner() throws Exception {
        long now = System.currentTimeMillis();
        var location = com.autovoice.server.businesscatalog.context.RequestLocation.parse(Map.of("version", 1,
                "latitude", 39.9, "longitude", 116.4, "coordinateSystem", "WGS84",
                "capturedAtEpochMs", now - 1_000, "ageMs", 1_000,
                "accuracyMeters", 25, "source", "live"), now);
        var original = com.autovoice.server.businesscatalog.context.RequestLocation.attach(ctx, location);
        var enriched = com.autovoice.server.businesscatalog.context.RequestLocation.attach(ctx, location.enriched(39.901, 116.405, "北京市"));
        var contexts = new java.util.concurrent.CopyOnWriteArrayList<SessionContext>();
        var pending = new java.util.concurrent.CopyOnWriteArrayList<CompletableFuture<SessionContext>>();
        var travel = new com.autovoice.server.businesscatalog.TravelGuideProvider() {
            @Override public Reply prepare(Reply reply, String text, SessionContext context, String uid, OnlineAudioSink sink) {
                contexts.add(context);
                return reply;
            }
        };
        StreamingAsrProvider asr = (context, sink) -> new StreamingAsrSession() {
            @Override public void append(byte[] pcm) { }
            @Override public CompletableFuture<String> finish() { return CompletableFuture.completedFuture("找博物馆"); }
            @Override public void cancel() { }
        };
        var classic = new ClassicOnlineSpeechProvider(asr, (text, context) -> {
            contexts.add(context);
            return CompletableFuture.completedFuture(Reply.ofText("候选"));
        }, travel, (context, gate) -> {
            org.junit.jupiter.api.Assertions.assertSame(original, context);
            var future = new CompletableFuture<SessionContext>();
            pending.add(future);
            return future;
        });
        try (var provider = new HybridBusinessChatSpeechProvider(asr,
                BusinessSpeechDelegate.bind(classic, classic::completeBusinessText), null)) {
            for (int entry = 0; entry < 3; entry++) {
                var result = switch (entry) {
                    case 0 -> provider.processText("找博物馆", original, "text");
                    case 1 -> provider.process(new byte[]{1}, original, "batch");
                    default -> provider.openStream(original, "stream", OnlineAudioSink.NOOP, OnlineAsrSink.NOOP).finish();
                };
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (pending.size() <= entry && System.nanoTime() < deadline) Thread.sleep(5);
                assertEquals(entry + 1, pending.size());
                assertFalse(result.isDone());
                assertEquals(entry * 2, contexts.size());
                pending.get(entry).complete(enriched);
                result.get(2, TimeUnit.SECONDS);
            }
            assertEquals(6, contexts.size());
            contexts.forEach(context -> org.junit.jupiter.api.Assertions.assertSame(enriched, context));
        }
    }
}
