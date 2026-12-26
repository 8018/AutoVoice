package com.autovoice.server.app;

import com.autovoice.server.contracts.dialogue.Reply;

import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.server.contracts.SessionContext;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;

class NavigationRolloutTest {
    @Test void changingGateOnlyChangesSubsequentHandshakes() {
        var env = new MockEnvironment();
        var reads = new AtomicInteger();
        try (var registry = NavigationTurnAssemblyTest.source(reads)) {
            var service = new NavigationTurnService(
                    () -> env.getProperty("autovoice.navigation.proposal-enabled",Boolean.class,false),
                    registry,null,Clock.systemUTC(),text -> false,(c,d,v,r,s,e) -> NavigationTurnService.Review.UNAVAILABLE,null);
            assertFalse(service.available());
            env.setProperty("autovoice.navigation.proposal-enabled","true");
            assertTrue(service.available());
            var prior = new NavigationTurns.Connection("session","epoch",service);
            var context = new SessionContext("session","zh-CN",Map.of(
                    NavigationTurns.CONNECTION,prior, NavigationTurns.INPUT,
                    new NavigationTurns.Input("answer",new Reply.NavigationBase("draft",1,"shown"),"expect-1")));
            env.setProperty("autovoice.navigation.proposal-enabled","false");
            assertFalse(service.available());
            assertSame(prior,NavigationTurns.connection(context));
            var reply = service.complete(context,"第二个","answer",(text,ctx) -> {
                throw new AssertionError("rollback consumed a device answer");
            }).join();
            assertNull(reply.intent());
            assertNull(reply.navigation());
            assertEquals(0,reads.get());
        }
    }
}
