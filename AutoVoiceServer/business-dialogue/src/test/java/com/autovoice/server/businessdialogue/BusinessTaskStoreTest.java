package com.autovoice.server.businessdialogue;

import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.autovoice.server.businessdialogue.BusinessTaskStore.Status.*;

class BusinessTaskStoreTest {
    final TestClock clock = new TestClock();
    final BusinessTaskStore store = new BusinessTaskStore(clock, Duration.ofSeconds(60), Duration.ofSeconds(10), 2, 3, 3, 3);
    final BusinessTaskStore.Connection connection = store.open("owner", "session");

    BusinessTaskStore.Proposal first() {
        var prepared=store.prepare(connection, null, 0, Map.of("destination", "北京南站"), "expect-1");
        assertEquals(ACCEPTED, prepared.status(), "a live connection must be able to prepare its first pending task");
        assertNotNull(prepared.proposal());
        return prepared.proposal();
    }
    BusinessTaskStore.Receipt adopt(BusinessTaskStore.Proposal p, String event) {
        return store.adopt(connection, event, p.businessTaskId(), p.proposalId(), p.baseRevision());
    }

    @Test void preparingDoesNotCommitAndAdoptingCommitsExactlyOnce() {
        var p = first();
        assertEquals(0, store.snapshot(connection, p.businessTaskId()).orElseThrow().revision());
        assertTrue(store.snapshot(connection, p.businessTaskId()).orElseThrow().slots().isEmpty());
        assertEquals(ACCEPTED, adopt(p, "e1").status());
        assertEquals(1, store.snapshot(connection, p.businessTaskId()).orElseThrow().revision());
        assertEquals("北京南站", store.snapshot(connection, p.businessTaskId()).orElseThrow().slots().get("destination"));
        assertEquals(adopt(p, "e1"), adopt(p, "e1"));
        assertEquals(ACCEPTED, adopt(p, "different-event").status());
        assertEquals(1, store.snapshot(connection, p.businessTaskId()).orElseThrow().revision());
    }

    @Test void nextProposalReplacesSnapshotOnlyAfterAdoption() {
        var p = first(); adopt(p, "e1");
        var next = store.prepare(connection, p.businessTaskId(), 1, Map.of("destination", "天安门"), "expect-2").proposal();
        assertEquals("expect-1", store.snapshot(connection, p.businessTaskId()).orElseThrow().expectationId());
        assertEquals(ACCEPTED, adopt(next, "e2").status());
        assertEquals(2, store.snapshot(connection, p.businessTaskId()).orElseThrow().revision());
        assertEquals(Map.of("destination", "天安门"), store.snapshot(connection, p.businessTaskId()).orElseThrow().slots());
        assertEquals(STALE_REVISION, store.prepare(connection, p.businessTaskId(), 1, Map.of(), "old").status());
    }

    @Test void concurrentProposalsFromSameRevisionCannotBothCommit() throws Exception {
        var p = first();
        var q = store.prepare(connection, p.businessTaskId(), 0, Map.of("destination", "天安门"), "expect-2").proposal();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var a = pool.submit(() -> { start.await(); return adopt(p, "e1").status(); });
            var b = pool.submit(() -> { start.await(); return adopt(q, "e2").status(); }); start.countDown();
            assertEquals(Set.of(ACCEPTED, STALE_REVISION), Set.of(a.get(2, TimeUnit.SECONDS), b.get(2, TimeUnit.SECONDS)));
        }
        assertEquals(1, store.snapshot(connection, p.businessTaskId()).orElseThrow().revision());
    }

    @Test void conflictingEventCannotBeReboundToAnotherProposal() {
        var p = first(); adopt(p, "e1");
        var next = store.prepare(connection, p.businessTaskId(), 1, Map.of(), "expect-2").proposal();
        assertEquals(EVENT_CONFLICT, adopt(next, "e1").status());
        assertEquals(1, store.snapshot(connection, p.businessTaskId()).orElseThrow().revision());
        assertEquals(ACCEPTED, adopt(p, "e1").status());
    }

    @Test void payloadMismatchDoesNotConsumeOrAdoptProposal() {
        var p = first();
        assertEquals(STALE_REVISION, store.adopt(connection, "bad", p.businessTaskId(), p.proposalId(), 4).status());
        assertEquals(EVENT_CONFLICT, adopt(p, "bad").status());
        assertEquals(ACCEPTED, adopt(p, "good").status());
    }

    @Test void ownerSessionAndConnectionAreAllRequired() {
        var p = first(); var other = store.open("other", "session");
        assertEquals(CONTEXT_MISSING, store.adopt(other, "e", p.businessTaskId(), p.proposalId(), 0).status());
        assertTrue(store.snapshot(other, p.businessTaskId()).isEmpty());
        store.disconnect(other);
        var differentSession = store.open("owner", "different");
        assertEquals(CONTEXT_MISSING, store.adopt(differentSession, "e", p.businessTaskId(), p.proposalId(), 0).status());
        assertEquals(ACCEPTED, adopt(p, "e").status());
    }

    @Test void reconnectInvalidatesOldGenerationWithoutResuming() {
        var p = first(); var replacement = store.open("owner", "session");
        assertEquals(CONTEXT_MISSING, adopt(p, "e").status());
        assertEquals(CONTEXT_MISSING, store.adopt(replacement, "e", p.businessTaskId(), p.proposalId(), 0).status());
        store.disconnect(connection);
        assertEquals(ACCEPTED, store.prepare(replacement, null, 0, Map.of(), "new").status());
    }

    @Test void closeVetoesPendingButDoesNotCloseNextTask() {
        var p = first(); adopt(p, "e1");
        var pending = store.prepare(connection, p.businessTaskId(), 1, Map.of(), "expect-2").proposal();
        assertEquals(ACCEPTED, store.close(connection, p.businessTaskId()));
        assertEquals(TASK_CLOSED, adopt(pending, "late").status());
        var next = first();
        assertNotEquals(p.businessTaskId(), next.businessTaskId());
        assertEquals(TASK_CLOSED, store.close(connection, p.businessTaskId()));
        assertEquals(ACCEPTED, adopt(next, "next").status());
        assertEquals(ACCEPTED, adopt(p, "e1").status()); // receipt is historical, never reopens
        assertTrue(store.snapshot(connection, p.businessTaskId()).isEmpty());
    }

    @Test void unknownCloseDoesNotAffectActiveTask() {
        var p = first();
        assertEquals(CONTEXT_MISSING, store.close(connection, "unknown"));
        assertEquals(ACCEPTED, adopt(p, "e").status());
        assertEquals(BUSY, store.prepare(connection, null, 0, Map.of(), "other").status());
    }

    @Test void closedTaskRejectionCannotBeReboundToAnotherTask() {
        var old=first(); store.close(connection,old.businessTaskId());
        assertEquals(TASK_CLOSED,adopt(old,"late").status());
        var next=first();
        assertEquals(EVENT_CONFLICT,adopt(next,"late").status());
        assertEquals(0,store.snapshot(connection,next.businessTaskId()).orElseThrow().revision());
        assertEquals(TASK_CLOSED,adopt(old,"late").status());
    }

    @Test void missingTaskRejectionCannotBeReboundToARealTask() {
        assertEquals(CONTEXT_MISSING,store.adopt(connection,"missing","unknown-task","unknown-proposal",0).status());
        var next=first();
        assertEquals(EVENT_CONFLICT,adopt(next,"missing").status());
        assertEquals(0,store.snapshot(connection,next.businessTaskId()).orElseThrow().revision());
    }

    @Test void proposalExpiresAtExactDeadlineWithoutChangingSnapshot() {
        var p = first(); clock.advance(10);
        assertEquals(EXPIRED, adopt(p, "e1").status());
        assertEquals(0, store.snapshot(connection, p.businessTaskId()).orElseThrow().revision());
        var next = store.prepare(connection, p.businessTaskId(), 0, Map.of(), "next").proposal();
        assertEquals(ACCEPTED, adopt(next, "e2").status());
    }

    @Test void absoluteTaskTtlIsNotExtendedByAdoptionOrRetries() {
        var p = first(); adopt(p, "e"); clock.advance(59);
        assertEquals(ACCEPTED, adopt(p, "e").status()); clock.advance(1);
        assertEquals(CONTEXT_MISSING, adopt(p, "e").status());
        assertTrue(store.snapshot(connection, p.businessTaskId()).isEmpty());
        assertEquals(ACCEPTED, store.prepare(connection, null, 0, Map.of(), "fresh").status());
    }

    @Test void pendingCapacityIsBoundedAndExpiredPendingCanBeReplaced() {
        var p = first();
        for (int i=0; i<2; i++) assertEquals(ACCEPTED, store.prepare(connection, p.businessTaskId(), 0, Map.of(), "e"+i).status());
        assertEquals(BUSY, store.prepare(connection, p.businessTaskId(), 0, Map.of(), "full").status());
        clock.advance(10);
        assertEquals(ACCEPTED, store.prepare(connection, p.businessTaskId(), 0, Map.of(), "fresh").status());
    }

    @Test void fullReceiptCapacityNeverEvictsDedupAndCannotBlockClose() {
        var p = first(); adopt(p, "e1"); adopt(p, "e2"); adopt(p, "e3");
        var next = store.prepare(connection, p.businessTaskId(), 1, Map.of(), "next").proposal();
        assertEquals(BUSY, adopt(next, "e4").status());
        assertEquals(ACCEPTED, adopt(p, "e1").status());
        assertEquals(ACCEPTED, store.close(connection, p.businessTaskId()));
        assertEquals(BUSY, adopt(next, "e4").status()); // not admitted: no unremembered rejection receipt
        assertTrue(store.snapshot(connection,p.businessTaskId()).isEmpty()); // priority close still took effect
    }

    @Test void connectionCapacityIsBoundedAndReconnectCanReplaceItsOwnSlot() {
        store.open("other", "session");
        assertThrows(BusinessTaskStore.CapacityException.class, () -> store.open("third", "session"));
        var replacement = store.open("owner", "session");
        assertEquals(ACCEPTED, store.prepare(replacement, null, 0, Map.of(), "e").status());
    }

    @Test void closedTaskRetentionIsBoundedWithoutLosingDedupe() {
        var a=first(); adopt(a,"e"); store.close(connection,a.businessTaskId());
        var b=first(); store.close(connection,b.businessTaskId());
        var c=first(); store.close(connection,c.businessTaskId());
        assertEquals(BUSY,store.prepare(connection,null,0,Map.of(),"full").status());
        assertEquals(ACCEPTED,adopt(a,"e").status());
        clock.advance(60);
        assertEquals(ACCEPTED,store.prepare(connection,null,0,Map.of(),"fresh").status());
    }

    @Test void snapshotsAreImmutableAndDiagnosticsDoNotExposeSlots() {
        var slots=new HashMap<>(Map.of("destination","private-place-marker"));
        var p=store.prepare(connection,null,0,slots,"expect").proposal(); slots.clear(); adopt(p,"e");
        var snapshot=store.snapshot(connection,p.businessTaskId()).orElseThrow();
        assertEquals("private-place-marker", snapshot.slots().get("destination"));
        assertThrows(UnsupportedOperationException.class,()->snapshot.slots().clear());
        assertFalse(snapshot.toString().contains("private-place-marker"));
        assertFalse(p.toString().contains("private-place-marker"));
    }

    @Test void invalidAndOversizedInputsFailBeforeAllocatingState() {
        assertThrows(IllegalArgumentException.class,()->store.prepare(connection,null,-1,Map.of(),"e"));
        assertThrows(IllegalArgumentException.class,()->store.prepare(connection,null,0,Map.of("x","x".repeat(2049)),"e"));
        assertThrows(IllegalArgumentException.class,()->store.prepare(connection,null,0,Map.of(),""));
        assertEquals(ACCEPTED,store.prepare(connection,null,0,Map.of(),"valid").status());
    }

    static final class TestClock extends Clock {
        long now=1_000; void advance(long seconds){now+=seconds*1000;}
        public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId zone){return this;}
        public Instant instant(){return Instant.ofEpochMilli(now);}
    }
}
