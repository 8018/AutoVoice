package com.autovoice.server.speechqwenomni;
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
        var provider=new HybridBusinessChatSpeechProvider(asr,llm,null,null,TravelGuideProvider.NONE,LocationContextEnricher.NONE,port);
        try {
            assertEquals(proposal,provider.processText("帮我导航",ctx,"text").get(2,TimeUnit.SECONDS).reply().dialogue());
            assertEquals(proposal,provider.process(new byte[]{1},ctx,"speech").get(2,TimeUnit.SECONDS).reply().dialogue());
            assertEquals(List.of(ctx,ctx),inputs); assertEquals(0,models.get());
        } finally { provider.close(); }
    }
    @Test void unhandledBusinessInputFallsThroughOnce() throws Exception {
        var port=port(null,true); var provider=new HybridBusinessChatSpeechProvider(asr,llm,null,null,TravelGuideProvider.NONE,LocationContextEnricher.NONE,port);
        try { assertEquals("天气",provider.processText("天气",ctx,"text").get(2,TimeUnit.SECONDS).reply().text());
            assertEquals(1,inputs.size());assertEquals(1,models.get());
        } finally { provider.close(); }
    }
    @Test void cancellingTextCancelsBusinessPreparation() {
        var pending=new CompletableFuture<Reply>();var port=port(pending,false);var provider=new HybridBusinessChatSpeechProvider(asr,llm,null,null,TravelGuideProvider.NONE,LocationContextEnricher.NONE,port);
        try {var request=provider.processText("帮我导航",ctx,"text");assertFalse(request.isDone());request.cancel(true);assertTrue(pending.isCancelled());}
        finally { provider.close(); }
    }
}
