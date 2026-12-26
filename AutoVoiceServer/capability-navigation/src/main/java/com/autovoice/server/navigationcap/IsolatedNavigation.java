package com.autovoice.server.navigationcap;

import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import okio.Buffer;
import java.io.IOException;
import java.time.Clock;
import java.util.Map;
import java.util.function.BiFunction;

/** Reuse production search, geocoding, location conversion and hub enrichment with controlled transports. */
public final class IsolatedNavigation {
    private IsolatedNavigation() {}

    @FunctionalInterface
    public interface SearchTransport {
        String post(String path, String json) throws IOException;
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private static OkHttpClient isolated(SearchTransport transport) {
        return new OkHttpClient.Builder().addInterceptor(chain -> {
            var request = chain.request();
            var buffer = new Buffer();
            java.util.Objects.requireNonNull(request.body()).writeTo(buffer);
            String data = transport.post(request.url().encodedPath(), buffer.readUtf8());
            return new Response.Builder().request(request).code(200).message("OK").protocol(Protocol.HTTP_1_1)
                    .body(ResponseBody.create(data, MediaType.get("application/json"))).build();
        }).build();
    }

    public static NavigationCapability create(String provider, NavigationSearchPolicy policy, Clock clock,
            SearchTransport searchTransport, BiFunction<String,Map<String,String>,String> mapTransport) {
        NavigationCapability.PlaceSearch search = switch (provider) {
            case "amap" -> null;
            case "deepseek" -> new DeepSeekPlaceSearch(isolated(searchTransport), "isolated", "https://search.invalid/v1/", clock);
            default -> throw new IllegalArgumentException("unknown search provider");
        };
        // The source contains a marker only, never an endpoint or a map key.
        return new NavigationCapability(search, policy, marker -> "amap-rest".equals(marker)
                ? new AmapRoutePreview(clock, (path, params) -> JSON.readTree(mapTransport.apply(path, params))) : null);
    }
}
