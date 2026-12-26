package com.autovoice.server.gateway;

import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.businesscatalog.speech.RealtimeChatSession;
import com.autovoice.server.contracts.cost.DeviceIdentity;
import com.autovoice.server.contracts.invite.VoiceAccess;
import com.autovoice.server.contracts.cost.CostLedger.Amount;
import com.autovoice.server.contracts.cost.CostLedger.Quote;
import com.autovoice.server.contracts.AttemptTicket;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

import static com.autovoice.server.contracts.cost.CostLedger.Service.*;
import static org.junit.jupiter.api.Assertions.*;

class ChatBudgetTest {
    @Test void unrecognizedMeteringMessagesCannotReachTheLedger() {
        var quotes = new ArrayList<Quote>();
        var settled = new ArrayList<Amount>();
        var ledger = new VoiceAccess() {
            public DeviceIdentity consume(String ticket, String device) { throw new AssertionError(); }
            public boolean active(DeviceIdentity id) { return true; }
            public boolean charge(DeviceIdentity id, long ms, long units) { throw new AssertionError(); }
            public boolean reserve(DeviceIdentity id, String attempt, Quote quote) { return quotes.add(quote); }
            public void settle(String attempt, Amount amount) { settled.add(amount); }
        };
        try (var timer = Executors.newSingleThreadScheduledExecutor()) {
            var lease = new VoiceLease(ledger, new DeviceIdentity("m","d",1,"key"), reason -> fail(reason), timer);
            try {
                assertThrows(StageGate.Revoked.class, () -> lease.reserve(new AttemptTicket.Reservation() {}));
                var valid = new Quote(CHAT_OPEN, 1, 1);
                var ticket = lease.reserve(valid);
                assertEquals(List.of(valid), quotes);
                assertThrows(StageGate.Revoked.class, () -> ticket.settle(new AttemptTicket.Receipt() {}));
                assertTrue(settled.isEmpty());
            } finally {
                lease.stop();
            }
        }
    }

    @Test void unitPerMinuteIndependentAsrAndOnlyOneIncludedAnswer() {
        var quotes = new ArrayList<Quote>();
        var settled = new ArrayList<Integer>();
        ChatBudget budget = new ChatBudget(quote -> {
            int index = quotes.size();
            quotes.add(quote);
            return amount -> settled.add(index);
        });
        budget.begin(CHAT_OPEN);
        assertTrue(budget.accept(60 * 32_000));
        assertFalse(budget.accept(1));
        var first = budget.response();
        var second = budget.response();
        budget.begin(CHAT_RENEW);
        assertTrue(budget.accept(1));
        budget.response().settle(null);
        second.settle(null);
        first.settle(null);
        assertEquals(List.of(2, 1, 0), settled);
        assertEquals(List.of(CHAT_OPEN, CHAT_EXTRA, CHAT_RENEW),
                quotes.stream().map(Quote::service).toList());
        assertEquals(List.of(1, 0, 1), quotes.stream().map(Quote::modelUnits).toList());
        assertTrue(quotes.stream().allMatch(quote -> quote.ceilingNanos() == 1_500_000_000L));
    }

    @Test void readyReceiptAndRenewalGapBufferInOrderWithoutRecharging() throws Exception {
        var timer = new ScheduledThreadPoolExecutor(1) {
            Runnable renew;
            public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, long delay, long period, TimeUnit unit) {
                if (unit == TimeUnit.SECONDS && delay == 60 && period == 60) renew = task;
                return super.scheduleAtFixedRate(task, delay, period, unit);
            }
        };
        var socket = new VoiceGatewayHandlerTest.StubSession();
        var writes = new GatewayDownlink();
        var frames = new LinkedBlockingQueue<Integer>();
        var ready = new CountDownLatch(1);
        var quotes = new CopyOnWriteArrayList<Quote>();
        var access = new VoiceAccess() {
            long millis;
            public DeviceIdentity consume(String ticket, String device) { throw new AssertionError(); }
            public boolean active(DeviceIdentity id) { return true; }
            public boolean charge(DeviceIdentity id, long ms, long units) { millis += ms; return true; }
            public boolean reserve(DeviceIdentity id, String attempt, Quote quote) { return quotes.add(quote); }
            public void settle(String attempt, Amount amount) { throw new AssertionError(); }
        };
        var connection = new GatewayConnection(socket, writes, null, null, null, null, timer,
                1000, 100, (ctx, sink) -> new RealtimeChatSession() {
                    public void appendAudio(byte[] pcm) { frames.add(pcm.length); }
                    public void close() {}
                });
        connection.writer = writes.register(socket, connection.epoch);
        connection.ctx = new SessionContext("sid", "zh-CN", Map.of());
        connection.invited = true;
        connection.lease = new VoiceLease(access, new DeviceIdentity("m", "a", 1, "key"),
                ignored -> connection.close(), timer);
        try {
            var bridge = connection.realtimeChat;
            var ref = new TurnRef(connection.epoch, "u", "s", null, 1);
            bridge.negotiate(List.of(RealtimeChatBridge.CAPABILITY));
            bridge.admitted(ref);
            bridge.writing(ref);
            bridge.delivered(ref, OutboundFrame.Result.WRITTEN);
            socket.duringReady = () -> {
                bridge.appendIfActive(new byte[32]);
                ready.countDown();
            };
            bridge.start(Map.of("sessionId", "sid", "chatId", UUID.randomUUID().toString()));
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            GatewayWriteOrderTest.awaitWrites(connection.writer);
            assertEquals(32, frames.remove());
            bridge.appendIfActive(new byte[60 * 32_000 - 32]);
            assertEquals(60 * 32_000 - 32, frames.remove());
            bridge.appendIfActive(new byte[64]);
            bridge.appendIfActive(new byte[96]);
            assertTrue(frames.isEmpty());
            timer.renew.run();
            assertEquals(64, frames.poll(2, TimeUnit.SECONDS));
            assertEquals(96, frames.poll(2, TimeUnit.SECONDS));
            assertEquals(60_005, access.millis);
            assertEquals(List.of(CHAT_OPEN, CHAT_RENEW), quotes.stream().map(Quote::service).toList());
        } finally {
            connection.lease.stop();
            connection.close();
            writes.release(connection.writer);
            timer.shutdownNow();
        }
    }

    @Test void noReservationNoSegment() {
        var budget = new ChatBudget(quote -> {
            if (quote.service() == CHAT_OPEN) throw new StageGate.Revoked();
            return AttemptTicket.FREE;
        });
        assertThrows(StageGate.Revoked.class, () -> budget.begin(CHAT_OPEN));
        assertFalse(budget.accept(1));
    }
}
