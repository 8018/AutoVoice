package com.autovoice.server.gateway;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TurnOutputPermitTest {

    @Test
    void delayedAlarmAndTravelAdmissionDoNotExtendModelDeadline() {
        var now = new java.util.concurrent.atomic.AtomicLong();
        var permit = new TurnOutputPermit("u", "s");
        var operations = new GatewayConnection.Operations();
        new GatewayConnection.Owner(null, permit, null, operations);
        operations.bindDeadline(new TurnDeadline(42, now::get));
        assertTrue(operations.tryStart());
        assertTrue(operations.claimTravel() != null);
        operations.admitTravel(() -> {}, () -> true);
        now.set(42);
        assertTrue(operations.active());
        assertTrue(permit.allowsOutput());
        assertFalse(operations.tryStart());
        operations.finishDocument();
        assertFalse(operations.active());
    }

    @Test
    void completedRegistrationsDetachAndLateRegistrationsCancelImmediately() throws Exception {
        var operations = new GatewayConnection.Operations();
        new GatewayConnection.Owner(null, new TurnOutputPermit("u", "s"), null, operations);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        Runnable cancel = () -> {
            assertFalse(Thread.holdsLock(operations));
            calls.incrementAndGet();
        };
        var detached = operations.onCancel(cancel);
        operations.onCancel(cancel);
        detached.close();
        detached.close();
        operations.cancel();
        operations.cancel();
        assertEquals(1, calls.get());
        operations.onCancel(cancel).close();
        assertEquals(2, calls.get());
        assertFalse(operations.tryPaidStart());
    }

    @Test
    void revocationIsIdempotentAndWakesOnlyThisTurn() {
        TurnOutputPermit oldTurn = new TurnOutputPermit("u-old", "s-old");
        TurnOutputPermit currentTurn = new TurnOutputPermit("u-current", "s-current");

        assertTrue(oldTurn.allowsOutput());
        assertTrue(currentTurn.allowsOutput());
        assertTrue(oldTurn.revoke(TurnOutputPermit.RevocationReason.SUPERSEDED));

        assertFalse(oldTurn.allowsOutput());
        assertEquals(TurnOutputPermit.RevocationReason.SUPERSEDED, oldTurn.revoked().join());
        assertTrue(currentTurn.allowsOutput(), "旧轮撤销不得影响新轮");
        assertFalse(oldTurn.revoke(TurnOutputPermit.RevocationReason.CANCELLED));
        assertEquals(TurnOutputPermit.RevocationReason.SUPERSEDED, oldTurn.reason());
    }

    @Test
    void futureCallbacksNeverRunUnderPermitMonitor() {
        var permit = new TurnOutputPermit("u1", "s1");
        var locked = permit.revoked().thenApply(reason -> Thread.holdsLock(permit));
        permit.revoke(TurnOutputPermit.RevocationReason.CANCELLED);
        assertFalse(locked.join());
    }

    @Test
    void markingDoesNotWaitForAlreadyAdmittedOutput() throws Exception {
        var permit = new TurnOutputPermit("u1", "s1");
        try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            synchronized (permit) {
                var marked = workers.submit(() -> permit.markRevoked(TurnOutputPermit.RevocationReason.SUPERSEDED));
                assertTrue(marked.get(5, java.util.concurrent.TimeUnit.SECONDS));
                assertFalse(permit.allowsOutput());
                assertFalse(permit.revoked().isDone());
            }
            permit.wake();
            assertTrue(permit.revoked().isDone());
        }
    }

    @Test void revocationBeforeRetry() {
        var now = new java.util.concurrent.atomic.AtomicLong(11);
        var permit = new TurnOutputPermit("u", "s");
        var operations = new GatewayConnection.Operations();
        new GatewayConnection.Owner(null, permit, null, operations);
        assertTrue(operations.remainingNanos().isEmpty());
        operations.bindDeadline(new TurnDeadline(42, now::get));
        assertEquals(31, operations.remainingNanos().orElseThrow());
        now.set(40);
        assertEquals(2, operations.remainingNanos().orElseThrow());
        permit.revoke(TurnOutputPermit.RevocationReason.SUPERSEDED);
        assertFalse(operations.tryPaidStart());
        now.set(43);
        assertEquals(0, operations.remainingNanos().orElseThrow());
    }
}
