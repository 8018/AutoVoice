package com.autovoice.server.gateway;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.DialogueProposal;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;

import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.BusinessContext;
import com.autovoice.server.contracts.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.*;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
class DialogueWireRuntimeTest {
 static DialogueProposal proposal() throws Exception { return DialogueProposal.parse(DialogueWireCodecTest.JSON.readTree(DialogueWireCodecTest.PROPOSAL)); }
 @Test void onlyNonNavigationDirectivesReachTheDownlink() throws Exception {
   var cases=DialogueWireCodecTest.JSON.readTree(TestFixtures.read("business-dialogue-wire-v1.json"));
   var seen=new HashSet<String>();
   for(var entry:cases) {
     if(!"proposal".equals(entry.path("kind").asText()) || !entry.path("valid").asBoolean())continue;
     var p=DialogueProposal.parse(entry.get("value"));seen.add(p.directive().type());
     var setup=new SegmentPipelineTest();
     try {
       OnlineSpeechProvider provider=new OnlineSpeechProvider(){
         public CompletableFuture<OnlineSpeechResult> process(byte[] pcm,SessionContext ctx,String uid){return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofDialogue(p),"去博物馆"));}
         public String id(){return "dialogue-test";}
       };
       var pipeline=new SegmentPipeline(provider,setup.arbiter(),com.autovoice.server.nlu.NluService.NONE, setup.sink,setup.recorder);
       var spoken=pipeline.handleSegment(new byte[]{1,2},SegmentPipelineTest.CTX,"u-1");
       var textEndpoint=new GatewayTextEndpoint((text,ctx,uid)->CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofDialogue(p),"")));
       var typed=textEndpoint.process(new GatewayTextEndpoint.TextRequest("r","u","seg","去博物馆"),SegmentPipelineTest.CTX,new CompletableFuture<>());
       var messages=new ArrayList<String>();var session=session(messages);var downlink=new GatewayDownlink(s->true);
       var writer=downlink.register(session,1);
       for(var result:List.of(spoken,typed)) {
         assertEquals(p,result.dialogue());assertNull(result.intent());assertNull(result.text());
         if ("navigation".equals(p.domain()) || p.directive().completion()==DialogueProposal.Completion.LOCAL_EXECUTE
                 || p.directive() instanceof DialogueProposal.Execute) {
           assertThrows(IllegalArgumentException.class, () -> downlink.sendReply(session,result,"seg"));
           assertTrue(messages.isEmpty());
           continue;
         }
         downlink.sendReply(session,result,"seg");
         GatewayWriteOrderTest.awaitWrites(writer);
         var payload=(Map<?,?>)GatewayCodec.decode(messages.getLast()).get("payload");
         assertEquals("dialogue",payload.get("kind"));assertEquals(p,DialogueProposal.parse(payload.get("dialogue")));
       }
       downlink.release(writer);
     } finally {setup.shutdownScheduler();}
   }
   assertEquals(Set.of("ASK_INFO","SELECT","CONFIRM","EXECUTE","RESULT","ERROR"),seen);
 }
 @Test void realSpeechPipelinePreservesProposalAndAsrWithoutTextDowngrade() throws Exception {
   var p=proposal();var setup=new SegmentPipelineTest();
   try {
     OnlineSpeechProvider online=new OnlineSpeechProvider(){
       public CompletableFuture<OnlineSpeechResult> process(byte[] pcm,SessionContext ctx,String uid){return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofDialogue(p),"去博物馆"));}
       public String id(){return "dialogue-test";}
     };
     var pipeline=new SegmentPipeline(online,setup.arbiter(),com.autovoice.server.nlu.NluService.NONE, setup.sink,setup.recorder);
     var result=pipeline.handleSegment(new byte[]{1,2},SegmentPipelineTest.CTX,"u-1");
     assertEquals(p,result.dialogue()); assertEquals("去博物馆",result.asrText());assertNull(result.text());assertNull(result.intent());
     assertEquals(p,result.asStreamed().dialogue());assertEquals(p,result.withActionId("old",100).dialogue());assertEquals(p,result.withoutAction().dialogue());
   } finally {setup.shutdownScheduler();}
 }
 @Test void realTextEndpointPreservesProposalAndCancelledTurnProducesNothing() throws Exception {
   var p=proposal();var ctx=SegmentPipelineTest.CTX;
   var endpoint=new GatewayTextEndpoint((text,context,uid)->CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofDialogue(p),"")));
   var request=new GatewayTextEndpoint.TextRequest("r-1","u-1","seg-1","去博物馆");
   assertEquals(p,endpoint.process(request,ctx,new CompletableFuture<>()).dialogue());
   assertNull(endpoint.process(request,ctx,CompletableFuture.completedFuture(null)),"revoked turn must never win against already completed provider");
 }
 @Test void downlinkPreservesDialogueAndChecksLiveGuardOnEveryTurnIncludingGenericSend() throws Exception {
   var messages=new ArrayList<String>();var session=session(messages);var enabled=new AtomicBoolean(true);
   var link=new GatewayDownlink(s->enabled.get());var writer=link.register(session,1);var p=proposal();
   var result=new SegmentPipeline.SegmentResult(null,null,null,"去博物馆",null,null,false,null,0,p);
   link.sendReply(session,result,"seg-1");
   GatewayWriteOrderTest.awaitWrites(writer);
   var payload=(Map<?,?>)GatewayCodec.decode(messages.getFirst()).get("payload");
   assertEquals("dialogue",payload.get("kind"));assertEquals("seg-1",payload.get("segmentId"));assertEquals("去博物馆",payload.get("asrText"));
   assertEquals(p,DialogueProposal.parse(payload.get("dialogue")));
   enabled.set(false);
   assertThrows(IllegalStateException.class,()->link.sendReply(session,result,"seg-2"));
   assertThrows(IllegalStateException.class,()->link.send(session,"reply",Map.of("kind","dialogue","dialogue",p)));
   assertThrows(IllegalStateException.class,()->new GatewayDownlink().sendReply(session,result,"seg-3"));
   assertThrows(IllegalStateException.class,()->link.send(session,"dialogue_event_result",Map.of("inReplyToEventId","evt-1","businessTaskId","task-1","status","ACCEPTED")));
   assertEquals(1,messages.size());
   link.release(writer);
 }
 @Test void textInputFreezesBusinessContextAndRejectsLegacyMixing() throws Exception {
   var contexts=new ArrayList<SessionContext>();var endpoint=new GatewayTextEndpoint((text,ctx,uid)->{contexts.add(ctx);return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("收到"),""));});
   var business=new LinkedHashMap<String,Object>(Map.of("businessTaskId","task-1","businessRevision",0,"expectationId","e-1"));
   var input=new LinkedHashMap<String,Object>(Map.of("sessionId","s1","requestId","r","utteranceId","u","segmentId","seg","text","去博物馆","language","zh-CN","inputSource","text","contextVersion",1,"context",Map.of()));
   input.put("businessContext",business);
   var request=endpoint.validate(input,SegmentPipelineTest.CTX);business.put("businessRevision",9);
   endpoint.process(request,SegmentPipelineTest.CTX.withAttr("businessContext",new BusinessContext("other",3,"other-e")),new CompletableFuture<>());
   assertEquals(new BusinessContext("task-1",0,"e-1"),contexts.getFirst().attrs().get("businessContext"));
   input.put("navigationTaskId","old");assertThrows(GatewayTextEndpoint.InvalidTextRequest.class,()->endpoint.validate(input,SegmentPipelineTest.CTX));
 }
 static WebSocketSession session(List<String> messages) {
   return (WebSocketSession)Proxy.newProxyInstance(WebSocketSession.class.getClassLoader(),new Class<?>[]{WebSocketSession.class},(proxy,method,args)->switch(method.getName()){
     case "isOpen" -> true;case "getId" -> "wire-test";case "hashCode" -> System.identityHashCode(proxy);case "equals" -> proxy==args[0];case "getAttributes" -> new HashMap<>();
     case "sendMessage" -> {messages.add(((TextMessage)args[0]).getPayload());yield null;}
     case "getTextMessageSizeLimit","getBinaryMessageSizeLimit" -> 1000000;default -> null;
   });
 }
}
