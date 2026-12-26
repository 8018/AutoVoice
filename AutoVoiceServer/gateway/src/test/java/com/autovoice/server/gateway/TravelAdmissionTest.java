package com.autovoice.server.gateway;
import com.autovoice.server.businesscatalog.speech.OperationSink;

import com.autovoice.server.contracts.invite.ProviderPricing;
import com.autovoice.server.contracts.cost.DeviceIdentity;

import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.invite.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class TravelAdmissionTest implements VoiceAccess, OperationSink.Travel {
    @Override public com.autovoice.server.contracts.cost.CostLedger.Quote firstQuote() { return ProviderPricing.TRAVEL; }
    final AtomicInteger charges = new AtomicInteger(), starts = new AtomicInteger(), cancels = new AtomicInteger();
    final AtomicReference<String> denial = new AtomicReference<>();
    final CompletableFuture<Void> worker = new CompletableFuture<>();
    final GatewayDownlink output = new GatewayDownlink();
    final CompletableFuture<Void> cancelled = new CompletableFuture<>();
    volatile Runnable alarm;
    final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1) {
        @Override public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            assertEquals(60, unit.toSeconds(delay));
            alarm = command;
            return super.schedule(command, delay, unit);
        }
    };
    final GatewayStreamEndpoint endpoint = new GatewayStreamEndpoint(output, null, timer);
    final GatewayConnection st = new GatewayConnection(null, output, null, null, null, null, timer, 100, 0, null);
    final TurnOutputPermit permit = new TurnOutputPermit("u", "s");
    final GatewayConnection.Operations ops = new GatewayConnection.Operations();
    volatile int limit = 1;
    volatile Runnable onCharge = () -> {};
    volatile boolean throwing;
    volatile java.util.function.BooleanSupplier next;

    TravelAdmissionTest() {
        st.ctx = new SessionContext("session", "zh-CN", Map.of());
        st.lease = new VoiceLease(this, new DeviceIdentity("m", "d", 1, "k"), denial::set, timer);
        st.owners.put(new TurnRef(st.epoch, "u", "s", null, 1), new GatewayConnection.Owner(st.ctx, permit, null, ops));
        st.travelReady.put("u", permit);
        assertTrue(ops.prepareTravel(this, () -> {}));
    }

    @AfterEach void close() {
        st.lease.stop();
        ops.cancel();
        worker.complete(null);
        endpoint.close();
        st.connExecutor.shutdownNow();
        timer.shutdownNow();
    }

    public DeviceIdentity consume(String ticket, String device) { throw new AssertionError(); }
    public boolean active(DeviceIdentity id) { return true; }
    @Override public boolean reserve(DeviceIdentity id, String attempt,
                                     com.autovoice.server.contracts.cost.CostLedger.Quote quote) {
        return charge(id, 0, quote.modelUnits());
    }
    @Override public void settle(String attempt, com.autovoice.server.contracts.cost.CostLedger.Amount amount) {}
    public boolean charge(DeviceIdentity id, long millis, long units) {
        assertFalse(Thread.holdsLock(ops) || Thread.holdsLock(permit));
        assertEquals(1, units);
        onCharge.run();
        return charges.incrementAndGet() <= limit;
    }
    @Override public CompletionStage<Void> admit(java.util.function.BooleanSupplier nextAttempt) {
        next = nextAttempt;
        return admit();
    }
    public CompletionStage<Void> admit() {
        starts.incrementAndGet();
        if (throwing) throw new IllegalStateException();
        return worker;
    }
    public void cancel() { cancels.incrementAndGet(); cancelled.complete(null); }
    void start() { endpoint.onTravelStart(st, Map.of("utteranceId", "u", "segmentId", "s")); }
    long timers() {
        return timer.getQueue().stream().filter(task -> !((RunnableScheduledFuture<?>) task).isPeriodic()).count();
    }
    void clean() {
        assertTrue(st.travelReady.isEmpty());
        assertEquals(0, timers());
        assertEquals(0, output.drain.snapshot().get("travelProducers"));
    }
    void running() {
        assertEquals(1, charges.get());
        assertEquals(1, starts.get());
        assertEquals(1, timers());
        assertNull(denial.get());
        assertEquals(1, output.drain.snapshot().get("travelProducers"));
    }

    @Test void sequentialReplayAtLastUnit() {
        start();
        for (int i = 0; i < 10; i++) start();
        running();
        worker.complete(null);
        start();
        clean();
        assertEquals(1, charges.get());
    }

    @Test void concurrentReplayDuringCharge() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CompletableFuture<Void>();
        onCharge = () -> { entered.countDown(); release.join(); };
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(this::start);
            try {
                assertTrue(entered.await(3, SECONDS));
                onCharge = () -> {};
                var duplicates = new java.util.ArrayList<Future<?>>();
                for (int i = 0; i < 100; i++) duplicates.add(pool.submit(this::start));
                for (var duplicate : duplicates) duplicate.get(3, SECONDS);
            } finally { release.complete(null); }
            first.get(3, SECONDS);
        }
        running();
        worker.completeExceptionally(new IllegalStateException());
        clean();
    }

    @Test void documentCanReacquireAfterModelDeadlineButNeverAfterExit() {
        limit = 2;
        ops.bindDeadline(new TurnDeadline(1, () -> 2));
        assertFalse(ops.tryStart());
        start();
        running();
        assertFalse(ops.tryStart());
        assertTrue(next.getAsBoolean());
        assertFalse(ops.tryStart());
        worker.complete(null);
        assertFalse(next.getAsBoolean());
        assertEquals(2, charges.get());
        clean();
    }

    @Test void releaseDuringGenerationCancelsExactHandleOnce() {
        start();
        running();
        ops.release();
        ops.release();
        ops.cancel();
        assertFalse(next.getAsBoolean());
        assertEquals(1, charges.get());
        assertEquals(1, cancels.get());
        worker.complete(null);
        clean();
    }

    @Test void exhausted() {
        limit = 0;
        start();
        start();
        assertEquals(1, charges.get());
        assertEquals(0, starts.get());
        assertEquals("QUOTA_EXCEEDED", denial.get());
        assertEquals(1, cancels.get());
        clean();
    }

    @Test void revokedBeforeAdmission() {
        permit.revoke(TurnOutputPermit.RevocationReason.CANCELLED);
        start();
        assertEquals(0, charges.get());
        assertEquals(0, starts.get());
    }

    @Test void revokedDuringCharge() {
        onCharge = () -> permit.revoke(TurnOutputPermit.RevocationReason.CANCELLED);
        start();
        assertEquals(1, charges.get());
        assertEquals(0, starts.get());
        assertEquals(1, cancels.get());
        clean();
    }

    @Test void timeoutClosesDocumentButWaitsForWorker() throws Exception {
        start();
        running();
        alarm.run();
        cancelled.get(3, SECONDS);
        start();
        assertEquals(1, charges.get());
        assertEquals(1, cancels.get());
        assertEquals(0, timers());
        assertTrue(st.travelReady.isEmpty());
        assertEquals(1, output.drain.snapshot().get("travelProducers"));
        worker.complete(null);
        clean();
    }

    @Test void dispatchFailure() {
        throwing = true;
        assertThrows(IllegalStateException.class, this::start);
        assertEquals(1, cancels.get());
        clean();
    }

    @Test void oldCompletionCannotRemoveReplacementOrReleaseRunningWorkerEarly() {
        start();
        running();
        permit.revoke(TurnOutputPermit.RevocationReason.CANCELLED);
        ops.cancel();
        assertEquals(1, cancels.get());
        assertEquals(0, timers());
        assertEquals(1, output.drain.snapshot().get("travelProducers"));
        var next = new TurnOutputPermit("u", "s");
        st.travelReady.put("u", next);
        worker.complete(null);
        assertSame(next, st.travelReady.get("u"));
        assertEquals(0, output.drain.snapshot().get("travelProducers"));
    }
}
