package com.autovoice.server.navigationcap;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.*;
import java.util.*;
import java.time.Clock;
import okhttp3.OkHttpClient;
import com.fasterxml.jackson.databind.ObjectMapper;

public final class MapBindingFixture {
    public static NavigationCapability.Bound make(String url, java.util.function.Consumer<String> monitor,
                                                   Runnable onConversionRead) {
        var map = new AmapRoutePreview(Clock.systemUTC(), (path, params) -> {
            monitor.accept(path);
            var response = new ObjectMapper().createObjectNode();
            if (!path.contains("convert")) return response.put("status", "0");
            response.put("status", "1");
            // Conversion transport has returned. Stop at the last value read before reverse geocoding.
            response.set("locations", new com.fasterxml.jackson.databind.node.TextNode("116.397499,39.908722") {
                @Override public String asText(String fallback) {
                    onConversionRead.run();
                    return super.asText(fallback);
                }
            });
            return response;
        });
        NavigationCapability.PlaceSearch search = url == null ? null : new DeepSeekPlaceSearch(
                new OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build(), "test", url, Clock.systemUTC());
        return new NavigationCapability(search, NavigationSearchPolicy.DEFAULT, ignored -> map)
                .bind("https://offline.invalid", tools(), (name, args, gate) -> {
                    gate.start();
                    monitor.accept(name);
                    return name.equals("maps_text_search")
                            ? "{\"pois\":[{\"name\":\"上海博物馆\",\"address\":\"人民大道201号\"}]}"
                            : "{\"geocodes\":[{\"city\":\"上海市\",\"location\":\"121.47,31.22\"}]}";
                });
    }

    private static Map<String, FunctionTool> tools() {
        Map<String, FunctionTool> tools = new LinkedHashMap<>();
        tools.put("maps_text_search", new FunctionTool("maps_text_search", "", schema("keywords", "city")));
        tools.put("maps_around_search", new FunctionTool("maps_around_search", "",
                schema("keywords", "location", "radius")));
        tools.put("maps_regeocode", new FunctionTool("maps_regeocode", "", schema("location")));
        tools.put("maps_geo", new FunctionTool("maps_geo", "", schema("address", "city")));
        return tools;
    }

    private static String schema(String... names) {
        StringBuilder out = new StringBuilder("{\"type\":\"object\",\"properties\":{");
        for (int i = 0; i < names.length; i++) {
            if (i > 0) out.append(',');
            out.append('"').append(names[i]).append("\":{\"type\":\"string\"}");
        }
        return out.append("}}").toString();
    }
}
