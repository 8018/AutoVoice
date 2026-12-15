package com.autovoice.server.gateway;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import java.util.*;

class NewsStreamEndpointTest {
    @Test void admitOnceAndVerifyFrames() {
        var permit = new TurnOutputPermit("u","s");
        var frames = new ArrayList<Map<String,Object>>();
        var task = new NewsStreamEndpoint(permit, frames::add);
        assertFalse(task.start("u","s",Runnable::run));
        assertTrue(task.prepare(out -> { out.accept("**新闻**"); out.accept("内容"); }, () -> {}));
        assertTrue(task.arm());
        assertFalse(task.start("u","bad",Runnable::run));
        assertTrue(task.start("u","s",Runnable::run));
        assertFalse(task.start("u","s",Runnable::run));
        assertEquals(List.of(0,1,2,3), frames.stream().map(f -> f.get("seq")).toList());
        assertEquals("新闻内容",frames.get(3).get("speakText"));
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
