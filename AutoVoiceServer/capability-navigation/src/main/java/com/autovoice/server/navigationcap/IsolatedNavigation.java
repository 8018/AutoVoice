package com.autovoice.server.navigationcap;

import com.fasterxml.jackson.databind.JsonNode;
import okhttp3.OkHttpClient;
import java.time.Clock;
import java.util.Map;
import java.util.function.BiFunction;

/** Reuse production search, geocoding, location conversion and hub enrichment with controlled transports. */
public final class IsolatedNavigation {
    private IsolatedNavigation() {}

    public static NavigationCapability create(String provider, NavigationSearchPolicy policy, Clock clock,
            OkHttpClient searchTransport, BiFunction<String,Map<String,String>,JsonNode> mapTransport) {
        NavigationCapability.PlaceSearch search = switch (provider) {
            case "amap" -> null;
            case "deepseek" -> new DeepSeekPlaceSearch(searchTransport, "isolated", "https://search.invalid/v1/", clock)::search;
            default -> throw new IllegalArgumentException("unknown search provider");
        };
        // The source contains a marker only, never an endpoint or a map key.
        return new NavigationCapability(search, policy, marker -> "amap-rest".equals(marker)
                ? new AmapRoutePreview(clock, mapTransport::apply) : null);
    }
}
