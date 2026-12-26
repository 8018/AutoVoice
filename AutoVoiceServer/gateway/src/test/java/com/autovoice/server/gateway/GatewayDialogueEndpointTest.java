package com.autovoice.server.gateway;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;

import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEvent;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEventResult;
import com.autovoice.server.contracts.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;
class GatewayDialogueEndpointTest {
    static DialogueEvent event(String id){return new DialogueEvent("s1",id,DialogueEvent.Type.ADOPT_PROPOSAL,"task1",0,"p1",null,null,null,null,null,null,null);}
    @Test void timedOutEventCannotStageOrSendItsLateProposal() throws Exception {
        var port=new GatewayBusinessDialogueTest.Port();port.eventFuture=new CompletableFuture<>();var timer=Executors.newSingleThreadScheduledExecutor();
        var messages=new CopyOnWriteArrayList<String>();var session=DialogueWireRuntimeTest.session(messages);var pending=new AtomicInteger();
        var link=new GatewayDownlink(s->true);var writer=link.register(session,1);
        try(var endpoint=new GatewayDialogueEndpoint(port,link,timer,30)){
            endpoint.request(session,new SessionContext("s1","zh-CN",Map.of()),event("e1"),pending,new Object(),()->true);
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);while(messages.isEmpty()&&System.nanoTime()<until)Thread.sleep(5);
            assertEquals(1,messages.size());assertTrue(messages.getFirst().contains("BUSY"));assertEquals(0,pending.get());
            port.eventFuture.complete(new BusinessDialogue.EventResponse(new DialogueEventResult("e1","task1",DialogueEventResult.Status.ACCEPTED,"p1",1L),GatewayBusinessDialogueTest.proposal()));
            assertEquals(0,port.stages.get());assertEquals(1,messages.size());
        }finally{link.release(writer);timer.shutdownNow();}
    }
    @Test void fullOrdinaryEventCapacityStillAllowsClose() throws Exception {
        var port=new GatewayBusinessDialogueTest.Port();port.eventFuture=new CompletableFuture<>();var timer=Executors.newSingleThreadScheduledExecutor();
        var messages=new CopyOnWriteArrayList<String>();var session=DialogueWireRuntimeTest.session(messages);var pending=new AtomicInteger(16);
        var link=new GatewayDownlink(s->true);var writer=link.register(session,1);
        try(var endpoint=new GatewayDialogueEndpoint(port,link,timer,1000)){
            var close=new DialogueEvent("s1","close1",DialogueEvent.Type.CLOSE,"task1",0,null,null,null,null,null,"USER_CANCELLED",null,null);
            endpoint.request(session,new SessionContext("s1","zh-CN",Map.of()),close,pending,new Object(),()->true);
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);while(port.events.get()==0&&System.nanoTime()<until)Thread.sleep(5);
            assertEquals(1,port.events.get(),"closing must not be denied by occupied query capacity");
        }finally{link.release(writer);timer.shutdownNow();}
    }
}
