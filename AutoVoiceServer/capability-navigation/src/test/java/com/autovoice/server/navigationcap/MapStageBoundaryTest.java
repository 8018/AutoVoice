package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class MapStageBoundaryTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void eachAirportSuffixNeedsPermission() throws Exception {
        var roots = json.createArrayNode();
        roots.addObject().put("poiname", "深圳宝安机场");
        var sends = new AtomicInteger();
        var hubs = new HubAccessPoints((path, params) -> {
            sends.incrementAndGet();
            return json.createObjectNode().put("status", "0");
        });
        assertThrows(StageGate.Revoked.class, () -> hubs.expand("深圳", roots, () -> sends.get() == 0));
        assertEquals(1, sends.get());
        hubs.expand("深圳", roots, StageGate.OPEN);
        assertEquals(4, sends.get());
    }

    @Test void serviceUnavailableFollowUpRequiresFreshAdmission() throws Exception {
        try (var server = new okhttp3.mockwebserver.MockWebServer()) {
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0);
            server.enqueue(new okhttp3.mockwebserver.MockResponse().setResponseCode(503).addHeader("Retry-After", "0"));
            server.enqueue(new okhttp3.mockwebserver.MockResponse().setBody("{\"results\":[]}"));
            var search = new DeepSeekPlaceSearch(new OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build(),
                    "test", "http://127.0.0.1:" + server.getPort(), Clock.systemUTC());
            assertThrows(StageGate.Revoked.class, () -> search.search(new StageGate() {
                public boolean tryStart() { return true; }
                public boolean tryPaidStart() { return server.getRequestCount() == 0; }
            },
                    "maps_text_search", "{\"keywords\":\"火车站\",\"city\":\"北京市\"}", null));
            assertEquals(1, server.getRequestCount());
        }
    }

    @Test void blockedSearchReleasesRealHttpCallOnCancellation() throws Exception {
        try (var server = new okhttp3.mockwebserver.MockWebServer()) {
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0);
            server.enqueue(new okhttp3.mockwebserver.MockResponse()
                    .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE));
            var http = new OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build();
            var search = new DeepSeekPlaceSearch(http, "test", "http://127.0.0.1:" + server.getPort(), Clock.systemUTC());
            var cancel = new java.util.concurrent.atomic.AtomicReference<Runnable>();
            var paid = new AtomicInteger();
            var gate = new StageGate() {
                public boolean tryStart() { return true; }
                public boolean tryPaidStart() { paid.incrementAndGet(); return true; }
                public AutoCloseable onCancel(Runnable action) {
                    cancel.set(action);
                    return () -> cancel.compareAndSet(action, null);
                }
            };
            var result = CompletableFuture.supplyAsync(() -> search.search(gate, "maps_text_search",
                    "{\"keywords\":\"火车站\",\"city\":\"北京市\"}", null));
            assertNotNull(server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS));
            var call = http.dispatcher().runningCalls().getFirst();
            cancel.get().run();
            result.handle((v, error) -> null).get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(call.isCanceled());
            assertEquals(0, http.dispatcher().runningCallsCount());
            assertNull(cancel.get());
            assertEquals(1, paid.get());
        }
    }

    @Test void revocationAfterCityLookupPreventsSearch() {
        var sends = new AtomicInteger();
        var http = new OkHttpClient.Builder().addInterceptor(chain -> {
            fail("unexpected search");
            return null;
        }).build();
        var search = new DeepSeekPlaceSearch(http, "test", "http://127.0.0.1/", Clock.systemUTC());
        assertThrows(StageGate.Revoked.class, () -> search.search(() -> sends.get() == 0,
                "maps_around_search", "{\"keywords\":\"火车站\",\"location\":\"116.4,39.9\"}", (name, args) -> {
                    assertEquals("maps_regeocode", name);
                    sends.incrementAndGet();
                    return "{\"city\":\"北京市\"}";
                }));
        assertEquals(1, sends.get());
    }

    @Test void wrappedRevocationNeverDegradesToMissingLocationOrToolFailure() {
        var revoked = new StageGate.Revoked();
        var wrapped = new CompletionException(revoked);
        LocationContextEnricher sync = (context, gate) -> { throw wrapped; };
        LocationContextEnricher async = (context, gate) -> CompletableFuture.failedFuture(wrapped);
        for (var enricher : List.of(sync, async)) {
            var result = enricher.then(null, StageGate.OPEN, context -> fail("unexpected model"));
            assertSame(revoked, assertThrows(StageGate.Revoked.class, result::join));
        }
        var planner = new AmapRoutePreview(Clock.systemUTC(), (path, params) -> { throw wrapped; });
        assertSame(revoked, assertThrows(StageGate.Revoked.class,
                () -> planner.geocode("{\"address\":\"北京南站\"}", StageGate.OPEN)));
    }
}
