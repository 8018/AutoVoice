package com.autovoice.server.gateway;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TurnCompletionTest {
    @Test void discardBeforeLateAlarmRevokesPermit() throws Exception { expireBeforeAlarm(false); }

    @Test void replyClaimBeforeLateAlarmRevokesPermit() throws Exception { expireBeforeAlarm(true); }

    @Test void lateReadCannotReopenDiscardedTurn() throws Exception {
        var socket = new GatewayWriteOrderTest.Socket();
        socket.release.countDown();
        try (var gateway = GatewayWriteOrderTest.gateway()) {
            gateway.afterConnectionEstablished(socket);
            var st = gateway.handshake().connection(socket);
            var ref = new TurnRef(st.epoch, "u", "s", null, 1);
            var permit = new TurnOutputPermit("u", "s");
            var token = new TurnCompletion(st, ref, permit, gateway.handshake().downlink(), true);
            st.owners.put(ref, new GatewayConnection.Owner(null, permit, token, new GatewayConnection.Operations()));
            token.discard();
            token.result(out -> org.junit.jupiter.api.Assertions.fail("late candidate"));
            token.result(out -> org.junit.jupiter.api.Assertions.fail("duplicate candidate"));
            GatewayWriteOrderTest.awaitWrites(st.writer);
            assertTrue(socket.frames.isEmpty());
        }
    }

    private void expireBeforeAlarm(boolean replaceReply) throws Exception {
        var socket = new GatewayWriteOrderTest.Socket();
        socket.release.countDown();
        try (var gateway = GatewayWriteOrderTest.gateway();
             var timer = Executors.newSingleThreadScheduledExecutor()) {
            gateway.afterConnectionEstablished(socket);
            var st = gateway.handshake().connection(socket);
            st.turnTerminal = true;
            var ref = new TurnRef(st.epoch, "u", "s", null, 1);
            var permit = new TurnOutputPermit("u", "s");
            var token = new TurnCompletion(st, ref, permit, gateway.handshake().downlink(), false);
            st.owners.put(ref, new GatewayConnection.Owner(null, permit, token, new GatewayConnection.Operations()));
            var now = new AtomicLong();
            token.arm(TurnDeadline.start(15_000, false, now::get), timer.schedule(() -> {}, 1, TimeUnit.DAYS));
            var locked = permit.revoked().thenApply(reason -> Thread.holdsLock(st.turns));
            try {
                if (replaceReply) {
                    token.result(out -> {
                        advance(now, 15_000);
                        out.send(socket, "reply", Map.of("kind", "text", "text", "late"));
                    });
                } else {
                    advance(now, 15_000);
                    token.discard();
                }
                GatewayWriteOrderTest.awaitWrites(st.writer);
                assertEquals(1, socket.frames.size());
                assertTrue(socket.frames.remove().contains("TIMED_OUT"));
                assertEquals(TurnOutputPermit.RevocationReason.CANCELLED, permit.reason());
                assertEquals(false, locked.getNow(null));
            } finally {
                token.stopTimer();
            }
        }
    }

    @Test void oneMonotonicBudgetAcrossQueuePreparationAndWaitEvenAcrossNanoTimeWrap() {
        for (boolean text : new boolean[]{false, true}) {
            for (long safety : new long[]{15_000, 45_000, 60_000}) {
                var now = new AtomicLong(Long.MAX_VALUE - 3);
                var deadline = TurnDeadline.start(safety, text, now::get);
                long limit = text ? Math.min(safety, 45_000) : safety;
                advance(now, 8_000);
                assertEquals(limit - 8_000, remaining(deadline));
                advance(now, 3_000);
                assertEquals(limit - 11_000, remaining(deadline));
                if (limit > 20_000) {
                    advance(now, 9_000);
                    assertEquals(limit - 20_000, remaining(deadline));
                }
                advance(now, remaining(deadline) - 1);
                assertEquals(1, remaining(deadline));
                advance(now, 1);
                assertEquals(0, remaining(deadline));
                advance(now, 1);
                assertEquals(0, remaining(deadline));
            }
        }
    }

    private static void advance(AtomicLong now, long ms) { now.addAndGet(TimeUnit.MILLISECONDS.toNanos(ms)); }
    private static long remaining(TurnDeadline d) { return TimeUnit.NANOSECONDS.toMillis(d.remainingNanos()); }
}
