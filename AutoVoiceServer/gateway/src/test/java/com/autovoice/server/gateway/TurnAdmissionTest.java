package com.autovoice.server.gateway;

import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static com.autovoice.server.gateway.TurnAdmission.*;
import static org.junit.jupiter.api.Assertions.*;

class TurnAdmissionTest {
    private static Identity voice(long epoch, int n) {
        return new Identity(epoch, "u" + n, "s" + n, null);
    }

    @Test
    void concurrentConfirmationAndCancellationHaveOneWinnerForEachPermit() throws Exception {
        try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (int n = 0; n < 100; n++) {
                var turns = new TurnAdmission<String>(1);
                var a = turns.offerText(new Identity(1, "u1", "s1", "r7"), "A");
                var b = turns.register(voice(1, 2));
                var gate = new java.util.concurrent.CountDownLatch(1);
                var confirm = workers.submit(() -> {
                    gate.await();
                    return turns.confirm(b.ref(), Evidence.TURN_COMMIT);
                });
                var cancel = workers.submit(() -> {
                    gate.await();
                    return turns.finish(b.ref(), Outcome.CANCELLED);
                });
                gate.countDown();
                var first = confirm.get(5, java.util.concurrent.TimeUnit.SECONDS);
                var second = cancel.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(1, second.released().size());
                assertSame(b.ref(), second.actions().getFirst().ref());
                assertEquals(a.permit().allowsOutput() ? 0 : 1, first.actions().size());
                assertEquals(a.permit().allowsOutput() ? 1 : 2, turns.snapshot().highWater());
                assertNull(turns.snapshot().recording());
                first.wake();
                second.wake();
                assertTrue(b.permit().revoked().isDone());
            }
        }
    }

    @Test
    void turn09() {
        for (int seed : new int[]{11, 23, 47, 89, 131}) {
            var random = new Random(seed);
            var clock = new AtomicLong();
            long epoch = 1;
            var admission = new TurnAdmission<Integer>(epoch, clock::get);
            var history = new ArrayList<TurnRef>();
            // Oracle: one recording, FIFO of ended recordings, independent integer watermarks.
            var work = new java.util.IdentityHashMap<TurnRef, Integer>();
            var permitted = new ArrayList<TurnRef>();
            var fifo = new ArrayList<TurnRef>();
            TurnRef recording = null;
            long order = 0, high = 0;
            boolean closed = false;
            for (int i = 1; i <= 20_000; i++) {
                try {
                    if (closed && random.nextInt(5) == 0) {
                        admission = new TurnAdmission<>(++epoch, clock::get);
                        high = order = 0;
                        closed = false;
                    }
                    TurnRef target = switch (random.nextInt(5)) {
                        case 0 -> history.isEmpty() ? null : history.get(random.nextInt(history.size()));
                        case 1, 2 -> recording;
                        default -> fifo.isEmpty() ? null : fifo.get(random.nextInt(fifo.size()));
                    };
                    boolean live = target != null && (target == recording || fifo.contains(target));
                    int op = random.nextInt(40);
                    Transition<Integer> change = null;
                    Integer start = null;
                    var revoked = new ArrayList<TurnRef>();
                    int releases = 0;
                    if (op < 10) {
                        var reg = admission.register(voice(epoch, i));
                        if (!closed && recording == null && fifo.size() < 2) {
                            recording = reg.ref();
                            assertEquals(new TurnRef(epoch, "u" + i, "s" + i, null, ++order), recording);
                            history.add(recording);
                            permitted.add(recording);
                        } else assertNull(reg.ref());
                    } else if (op < 18) {
                        change = admission.offerAndConfirm(target, i, Evidence.NONE);
                        if (live && recording == target && target.order() >= high) {
                            if (fifo.isEmpty()) start = i;
                            fifo.add(target);
                            work.put(target, i);
                            recording = null;
                        }
                    } else if (op < 28) {
                        change = admission.confirm(target, Evidence.FINAL_ASR);
                        if (live && target.order() > high) {
                            high = target.order();
                            for (var ref : permitted) if (ref.order() < high) revoked.add(ref);
                        }
                    } else if (op < 37) {
                        change = admission.finish(target, op < 33 ? Outcome.CANCELLED : Outcome.COMPLETE);
                        if (live) {
                            releases = 1;
                            if (op < 33 && permitted.contains(target)) revoked.add(target);
                            if (target == recording) recording = null;
                            else {
                                boolean promote = fifo.size() == 2 && fifo.getFirst() == target;
                                fifo.remove(target);
                                if (promote) start = work.get(fifo.getFirst());
                            }
                        }
                    } else if (op < 39) {
                        clock.addAndGet(120_000_000_000L);
                        change = admission.cleanup(target);
                        if (!live && permitted.contains(target)) revoked.add(target);
                    } else {
                        change = admission.close();
                        releases = fifo.size() + (recording == null ? 0 : 1);
                        revoked.addAll(permitted);
                        recording = null;
                        fifo.clear();
                        closed = true;
                    }
                    if (change != null) {
                        assertEquals(start, change.start());
                        assertEquals(releases, change.released().size());
                        assertEquals(revoked, change.actions().stream().map(Action::ref).toList());
                        permitted.removeAll(revoked);
                        change.wake();
                    }
                    var actual = admission.snapshot();
                    assertEquals(order, actual.lastOrder());
                    assertEquals(high, actual.highWater());
                    assertEquals(closed, actual.closed());
                    assertSame(recording, actual.recording());
                    assertSame(fifo.isEmpty() ? null : fifo.getFirst(), actual.processing());
                    assertSame(fifo.size() < 2 ? null : fifo.getLast(), actual.queued());
                } catch (Throwable failure) {
                    throw new AssertionError("seed=" + seed + " first failing prefix=" + i, failure);
                }
            }
        }
    }

    @Test
    void turn01And04OnlyFormalEvidenceSupersedesAndWakeIsDeferred() {
        for (var evidence : new Evidence[]{Evidence.TURN_COMMIT, Evidence.FINAL_ASR}) {
            var turns = new TurnAdmission<String>(1);
            var a = turns.offerText(new Identity(1, "u1", "s1", "r7"), "A");
            var b = turns.register(voice(1, 2));
            assertNull(turns.lookup(new Identity(1, "u1", "s1", "u1")));
            assertSame(a.ref(), turns.lookup(new Identity(1, "u1", "s1", "r7")));
            assertTrue(turns.confirm(b.ref(), Evidence.NONE).actions().isEmpty());
            assertTrue(turns.confirm(b.ref(), Evidence.TEXT).actions().isEmpty());
            assertEquals(1, turns.snapshot().highWater());
            assertTrue(a.permit().allowsOutput());
            var locked = a.permit().revoked().thenApply(reason -> Thread.holdsLock(turns));
            var change = turns.confirm(b.ref(), evidence);
            assertEquals(2, turns.snapshot().highWater());
            assertEquals(1, change.actions().size());
            assertSame(a.ref(), change.actions().getFirst().ref());
            assertFalse(a.permit().allowsOutput());
            assertFalse(a.permit().revoked().isDone());
            assertTrue(turns.confirm(b.ref(), evidence).actions().isEmpty());
            assertEquals(Decision.BUSY, turns.register(voice(1, 3)).decision());
            assertEquals(Decision.QUEUED, turns.offerAndConfirm(b.ref(), "B", evidence).decision());
            change.wake();
            assertFalse(locked.join());
            assertEquals("B", turns.finish(a.ref(), Outcome.COMPLETE).start());
            assertNull(turns.finish(a.ref(), Outcome.COMPLETE).start());
            assertTrue(b.permit().allowsOutput());
        }
    }

    @Test
    void turn04CandidateAbortAndLegacyAudioAreExact() {
        var turns = new TurnAdmission<String>(1);
        var a = turns.offerText(new Identity(1, "u1", "s1", "r7"), "A");
        var legacy = new Identity(1, "u2", null, null);
        var b = turns.register(legacy);
        assertNull(turns.lookup(legacy));
        assertEquals(Decision.INVALID, turns.confirm(b.ref(), Evidence.TURN_COMMIT).decision());
        turns.offerAndConfirm(b.ref(), "B", Evidence.NONE);
        turns.finish(b.ref(), Outcome.CANCELLED).wake();
        assertTrue(a.permit().allowsOutput());
        var c = turns.register(legacy);
        assertNotSame(b.ref(), c.ref());
        assertEquals(b.ref().order(), c.ref().order());
        assertTrue(turns.confirm(b.ref(), Evidence.FINAL_ASR).actions().isEmpty());
        assertTrue(a.permit().allowsOutput());
        assertEquals(Decision.CONFIRMED, turns.confirm(c.ref(), Evidence.FINAL_ASR).decision());
    }

    @Test
    void turn03ReplayCannotReviveFinishedOrExpiredRefs() {
        var clock = new AtomicLong();
        var turns = new TurnAdmission<String>(1, clock::get);
        var a = turns.register(voice(1, 1));
        turns.offerAndConfirm(a.ref(), "A", Evidence.FINAL_ASR);
        turns.finish(a.ref(), Outcome.COMPLETE);
        assertTrue(a.permit().allowsOutput()); // retained stream
        var b = turns.offerText(new Identity(1, "u2", "s2", "r7"), "B");
        assertEquals(1, b.actions().size());
        b.wake();
        for (int phase = 0; phase < 3; phase++) {
            if (phase == 1) turns.finish(b.ref(), Outcome.COMPLETE);
            if (phase == 2) {
                clock.set(119_999_999_999L);
                assertEquals(Decision.STALE, turns.cleanup(a.ref()).decision());
                clock.incrementAndGet();
                assertEquals(Decision.CLEANED, turns.cleanup(a.ref()).decision());
            }
            var before = turns.snapshot();
            for (int i = 0; i < 100; i++) {
                assertNull(turns.lookup(voice(1, 1)));
                assertNull(turns.lookup(voice(1, 9)));
                assertNull(turns.lookup(new Identity(1, "u1", "s2", null)));
                for (var proof : new Evidence[]{Evidence.TURN_COMMIT, Evidence.FINAL_ASR}) {
                    var replay = turns.confirm(a.ref(), proof);
                    assertTrue(replay.actions().isEmpty());
                    assertNull(replay.start());
                }
                assertEquals(before, turns.snapshot());
                assertTrue(b.permit().allowsOutput());
            }
        }
        var c = turns.register(voice(1, 1));
        assertEquals(3, c.ref().order());
        assertEquals(Decision.STALE, turns.cleanup(a.ref()).decision());
        assertSame(c.ref(), turns.lookup(voice(1, 1)));
        assertEquals(Decision.STALE, turns.confirm(new TurnRef(1, "u1", "s1", null, 3),
                Evidence.TURN_COMMIT).decision());
        assertEquals(2, turns.snapshot().highWater());
    }

    @Test
    void textCanTakeAnUnconfirmedPositionButCannotStealAnEarlyReservation() {
        for (boolean early : new boolean[]{false, true}) {
            var turns = new TurnAdmission<String>(1);
            var a = turns.offerText(new Identity(1, "u1", "s1", "r7"), "A");
            var b = turns.register(voice(1, 2));
            if (early) turns.confirm(b.ref(), Evidence.TURN_COMMIT).wake();
            var c = turns.offerText(new Identity(1, "u3", "s3", "r9"), "C");
            if (early) {
                assertEquals(Decision.BUSY, c.decision());
                assertTrue(b.permit().allowsOutput());
                assertEquals(Decision.QUEUED, turns.offerAndConfirm(b.ref(), "B", Evidence.NONE).decision());
            } else {
                assertEquals(Decision.QUEUED, c.decision());
                assertSame(b.ref(), c.released().getFirst().ref());
                assertFalse(b.permit().allowsOutput());
                assertEquals(Decision.STALE, turns.offerAndConfirm(b.ref(), "B", Evidence.NONE).decision());
            }
            var promotion = turns.finish(a.ref(), Outcome.COMPLETE).started();
            assertSame(early ? b.ref() : c.ref(), promotion.ref());
            assertSame(early ? b.permit() : c.permit(), promotion.permit());
        }
    }

    @Test
    void turn05RejectionsConsumeNothingAndRetryWorks() {
        var turns = new TurnAdmission<String>(1);
        var a = turns.register(voice(1, 1));
        turns.offerAndConfirm(a.ref(), "A", Evidence.TURN_COMMIT);
        var b = turns.register(new Identity(1, "u1", "s2", null));
        assertEquals(a.ref().order(), b.ref().order());
        assertNotSame(a.permit(), b.permit());
        turns.offerAndConfirm(b.ref(), "B", Evidence.FINAL_ASR);
        var before = turns.snapshot();
        var text = new Identity(1, "u3", "s3", "r9");
        assertEquals(Decision.BUSY, turns.offerText(text, "C").decision());
        assertEquals(Decision.BUSY, turns.register(voice(1, 4)).decision());
        assertEquals(Decision.INVALID, turns.register(voice(2, 4)).decision());
        assertEquals(Decision.INVALID, turns.offerText(new Identity(1, "u3", "s3", " "), "C").decision());
        assertEquals(before, turns.snapshot());
        assertTrue(a.permit().allowsOutput());
        turns.finish(b.ref(), Outcome.CANCELLED).wake();
        var c = turns.offerText(text, "C");
        assertEquals(2, c.ref().order());
        assertEquals(Decision.DUPLICATE, turns.offerText(new Identity(1, "u5", "s5", "r9"), "D").decision());
        assertEquals("C", turns.finish(a.ref(), Outcome.COMPLETE).start());
        var d = turns.register(voice(1, 4));
        assertEquals(3, d.ref().order());
        assertEquals(Decision.CONFIRMED, turns.confirm(d.ref(), Evidence.TURN_COMMIT).decision());
        assertEquals(2, turns.close().released().size());
        assertTrue(turns.close().released().isEmpty());
        assertFalse(d.permit().allowsOutput());
    }

}
