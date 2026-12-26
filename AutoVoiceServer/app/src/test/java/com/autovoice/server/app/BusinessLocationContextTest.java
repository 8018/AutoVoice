package com.autovoice.server.app;

import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.businesscatalog.context.RequestLocation;
import com.autovoice.server.contracts.SessionContext;
import org.junit.jupiter.api.Test;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BusinessLocationContextTest {
    @Test void enrichmentRunsOffCallerThreadAndTimeoutDegradesWithoutMutatingSnapshot() throws Exception {
        long now = System.currentTimeMillis();
        var location = RequestLocation.parse(Map.of("version", 1, "latitude", 39.9, "longitude", 116.4,
                "coordinateSystem", "WGS84", "capturedAtEpochMs", now - 1_000,
                "ageMs", 1_000, "accuracyMeters", 25, "source", "live"), now);
        var context = RequestLocation.attach(new SessionContext("s", "zh", Map.of()), location);
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var thread = new AtomicReference<Thread>();
        var registry = mock(LocationContextService.Source.class);
        when(registry.enrichLocation(eq(context), anyLong(), eq(StageGate.OPEN))).thenAnswer(ignored -> {
            thread.set(Thread.currentThread());
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
            return RequestLocation.attach(context, location.enriched(39.901, 116.405, "北京市"));
        });
        try (var enricher = new LocationContextService(registry, 1, 1, 200)) {
            var future = enricher.enrich(context, StageGate.OPEN);
            assertTrue(started.await(1, TimeUnit.SECONDS));
            assertNotSame(Thread.currentThread(), thread.get());
            assertFalse(future.isDone());
            assertSame(context, future.get(4, TimeUnit.SECONDS));
            release.countDown();
            assertNull(RequestLocation.from(context).city());
            assertNull(RequestLocation.from(future.join()).amapLatitude());
        } finally { release.countDown(); }
    }

    @Test void saturatedQueueTimesOutWithoutExecutingExpiredLocationReads() throws Exception {
        long now = System.currentTimeMillis();
        var location = RequestLocation.parse(Map.of("version", 1, "latitude", 39.9, "longitude", 116.4,
                "coordinateSystem", "WGS84", "capturedAtEpochMs", now - 1_000,
                "ageMs", 1_000, "accuracyMeters", 25, "source", "live"), now);
        var context = RequestLocation.attach(new SessionContext("s", "zh", Map.of()), location);
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var registry = mock(LocationContextService.Source.class);
        when(registry.enrichLocation(eq(context), anyLong(), eq(StageGate.OPEN))).thenAnswer(ignored -> {
            started.countDown();
            // Deliberately emulate a misbehaving dependency so queued-work cleanup is exercised.
            while (release.getCount() != 0) {
                try { release.await(); } catch (InterruptedException expected) { }
            }
            stopped.countDown();
            return context;
        });
        try (var enricher = new LocationContextService(registry, 1, 1, 200)) {
            var first = enricher.enrich(context, StageGate.OPEN);
            assertTrue(started.await(1, TimeUnit.SECONDS));
            var queued = enricher.enrich(context, StageGate.OPEN);
            assertSame(context, enricher.enrich(context, StageGate.OPEN).get(100, TimeUnit.MILLISECONDS), "full queue degrades immediately");
            assertSame(context, first.get(1, TimeUnit.SECONDS));
            assertSame(context, queued.get(1, TimeUnit.SECONDS));
            release.countDown();
            assertTrue(stopped.await(1, TimeUnit.SECONDS));
            // A new request can execute; the expired queued request must never execute in between.
            enricher.enrich(context, StageGate.OPEN).get(1, TimeUnit.SECONDS);
            verify(registry, times(2)).enrichLocation(eq(context), anyLong(), eq(StageGate.OPEN));
        } finally { release.countDown(); }
    }
}
