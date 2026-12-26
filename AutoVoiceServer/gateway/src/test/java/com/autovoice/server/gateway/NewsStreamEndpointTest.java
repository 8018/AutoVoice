package com.autovoice.server.gateway;

import static org.junit.jupiter.api.Assertions.*;
import com.autovoice.server.businesscatalog.NewsSlot;
import com.autovoice.server.contracts.cost.CostLedger.*;
import com.autovoice.server.contracts.AttemptTicket;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import java.util.*;

class NewsStreamEndpointTest {
    @Test void claimedGenerationReceivesItsOwnTicketExactlyOnce() {
        var endpoint = new NewsStreamEndpoint(new TurnOutputPermit("u","s"), frame -> {});
        var expected = new Quote(Service.NEWS, 42, 1);
        var actual = new ArrayList<AttemptTicket.Reservation>();
        var receipts = new ArrayList<Amount>();
        var amount = new Amount(3, 1, 1, 0, 0, 0, 1);
        assertTrue(endpoint.prepare(new NewsSlot.Generation() {
            public Quote quote() { return expected; }
            public void run(Consumer<String> delta) { fail(); }
            public void run(Consumer<String> delta, AttemptTicket ticket) {
                delta.accept("ok");
                ticket.settle(amount);
            }
        }, () -> {}));
        assertTrue(endpoint.arm());
        java.util.concurrent.Executor worker = task -> {
            endpoint.reserve(quote -> { actual.add(quote); return receipt -> receipts.add((Amount) receipt); });
            task.run();
        };
        assertFalse(endpoint.start("u", "bad", worker));
        assertTrue(endpoint.start("u", "s", worker));
        assertFalse(endpoint.start("u", "s", worker));
        assertEquals(List.of(expected), actual);
        assertEquals(List.of(amount), receipts);
    }

    @Test void legacyGenerationUsesTheNewsReservation() {
        var endpoint = new NewsStreamEndpoint(new TurnOutputPermit("u","s"), frame -> {});
        assertTrue(endpoint.prepare(out -> {}, () -> {}));
        var reservations = new ArrayList<AttemptTicket.Reservation>();
        endpoint.reserve(quote -> {
            reservations.add(quote);
            return AttemptTicket.FREE;
        });
        assertEquals(List.of(new Quote(Service.NEWS, 100_000_000L, 1)), reservations);
    }

    @Test void admitOnceAndVerifyFrames() {
        var permit = new TurnOutputPermit("u","s");
        var frames = new ArrayList<Map<String,Object>>();
        var task = new NewsStreamEndpoint(permit, frames::add);
        assertFalse(task.start("u","s",Runnable::run));
        assertTrue(task.prepare(out -> { out.accept("**新闻**。"); out.accept("内容"); }, () -> {}));
        assertTrue(task.arm());
        assertFalse(task.start("u","bad",Runnable::run));
        assertTrue(task.start("u","s",Runnable::run));
        assertFalse(task.start("u","s",Runnable::run));
        assertEquals(List.of(0,1,2,3), frames.stream().map(f -> f.get("seq")).toList());
        assertEquals("新闻。内容",frames.get(3).get("speakText"));
    }

    @Test void blockedNewsCancelsAndNeverCompletes() {
        var frames = new ArrayList<Map<String,Object>>();
        var task = new NewsStreamEndpoint(new TurnOutputPermit("u","s"), frames::add);
        var cancelled = new java.util.concurrent.atomic.AtomicInteger();
        task.prepare(out -> {
            out.accept("新闻摘要。谈种");
            out.accept("族歧视。");
            out.accept("迟到。");
        }, cancelled::incrementAndGet);
        task.arm();
        task.start("u","s",Runnable::run);
        assertEquals(List.of("start","delta","error"), frames.stream().map(f -> f.get("operation")).toList());
        assertEquals("新闻摘要。", frames.get(1).get("text"));
        assertEquals("不支持这个问题，换个别的吧。", frames.get(2).get("text"));
        assertEquals(1, cancelled.get());
    }

    @Test void revokeDuringOutput() {
        var permit = new TurnOutputPermit("u","s");
        var frames = new ArrayList<Map<String,Object>>();
        var task = new NewsStreamEndpoint(permit,frames::add);
        task.prepare(out -> {
            permit.revoke(TurnOutputPermit.RevocationReason.CANCELLED);
            out.accept("迟到");
        }, () -> {});
        task.arm();
        task.start("u","s",Runnable::run);
        assertEquals(1, frames.size());
    }
}
