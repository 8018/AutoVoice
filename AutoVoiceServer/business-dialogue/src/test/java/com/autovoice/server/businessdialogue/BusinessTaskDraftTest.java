package com.autovoice.server.businessdialogue;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.autovoice.server.businessdialogue.BusinessTaskStore.Status.*;
class BusinessTaskDraftTest {
 final BusinessTaskStore store=new BusinessTaskStore(Clock.systemUTC(),Duration.ofMinutes(2),Duration.ofSeconds(20),2,4,3,8);
 final BusinessTaskStore.Connection connection=store.open("owner","session");
 @Test void draftCannotOccupyOrBeAdoptedUntilStage() {
   var draft=store.draft(connection,null,0,Map.of("destination","北京南站"),"e1").proposal();
   assertTrue(store.snapshot(connection,draft.businessTaskId()).isEmpty(),"pure draft must not create an active task");
   assertEquals(CONTEXT_MISSING,store.adopt(connection,"early",draft.businessTaskId(),draft.proposalId(),0).status());
   var other=store.draft(connection,null,0,Map.of(),"e2");assertEquals(ACCEPTED,other.status());
   assertEquals(ACCEPTED,store.stage(connection,draft));
   assertEquals(ACCEPTED,store.adopt(connection,"adopt",draft.businessTaskId(),draft.proposalId(),0).status());
   assertEquals(BUSY,store.stage(connection,other.proposal()));
 }
 @Test void reconnectAndClosePreventLateDraftStage() {
   var draft=store.draft(connection,null,0,Map.of(),"e1").proposal();
   store.disconnect(connection);assertEquals(CONTEXT_MISSING,store.stage(connection,draft));
   var newer=store.open("owner","session");assertEquals(CONTEXT_MISSING,store.stage(newer,draft));
 }
 @Test void draftCapacityIsBoundedAndDoesNotCreateAdoptedState() {
   for(int i=0;i<3;i++)assertEquals(ACCEPTED,store.draft(connection,null,0,Map.of(),"e"+i).status());
   assertEquals(BUSY,store.draft(connection,null,0,Map.of(),"overflow").status());
 }
 @Test void replacementDraftPreservesActiveTaskUntilOutputStage() {
   var first=store.draft(connection,null,0,Map.of("destination","北京南站"),"first").proposal();store.stage(connection,first);store.adopt(connection,"adopt",first.businessTaskId(),first.proposalId(),0);
   var replacement=store.draft(connection,null,0,Map.of("destination","天安门"),"replacement").proposal();
   assertEquals(ACCEPTED,store.taskStatus(connection,first.businessTaskId()));assertTrue(store.snapshot(connection,replacement.businessTaskId()).isEmpty());
   assertEquals(ACCEPTED,store.stage(connection,replacement));assertEquals(TASK_CLOSED,store.taskStatus(connection,first.businessTaskId()));
 }
 @Test void expiredDraftCannotStageAndReleasesDraftCapacity() {
   var clock=new BusinessTaskStoreTest.TestClock();var limited=new BusinessTaskStore(clock,Duration.ofSeconds(60),Duration.ofSeconds(5),1,3,1,4);var c=limited.open("o","s");
   var draft=limited.draft(c,null,0,Map.of(),"e").proposal();clock.advance(6);
   assertNotEquals(ACCEPTED,limited.stage(c,draft));assertEquals(ACCEPTED,limited.draft(c,null,0,Map.of(),"new").status());
 }
}
