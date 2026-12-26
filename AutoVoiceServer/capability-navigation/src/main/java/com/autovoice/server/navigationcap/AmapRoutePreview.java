package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure;

import com.autovoice.server.businesscatalog.NavigationRoutePreview.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

final class AmapRoutePreview {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(AmapRoutePreview.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpUrl WEB = HttpUrl.get("https://restapi.amap.com/");
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).callTimeout(Duration.ofSeconds(3)).build();
    private static final OkHttpClient TURN_HTTP = TurnMapHttp.client(HTTP);
    private final Clock clock;
    private final WebQuery query;
    private final Map<LocationKey, LocationValue> locationCache = new LinkedHashMap<>();
    private record LocationKey(double latitude, double longitude, String crs, long capturedAt) {
        @Override public String toString() { return "LocationKey[redacted]"; }
    }
    private record LocationValue(Double latitude, Double longitude, String city, long expiresAt) {
        @Override public String toString() { return "LocationValue[redacted]"; }
    }

    @FunctionalInterface
    interface WebQuery {
        JsonNode get(String path, Map<String, String> params) throws IOException;
        default JsonNode get(String path, Map<String, String> params, long timeoutMs, StageGate gate) throws IOException {
            gate.start();
            return get(path, params);
        }
    }

    AmapRoutePreview(Clock clock, WebQuery query) {
        this.clock = clock;
        this.query = query;
    }

    HubAccessPoints hubAccessPoints() { return new HubAccessPoints(query); }

    String geocode(String argumentsJson, StageGate gate) {
        try {
            if (argumentsJson == null || argumentsJson.length() > 4096) throw new IOException();
            JsonNode args = JSON.readTree(argumentsJson);
            if (args == null || !args.isObject() || !args.path("address").isTextual()
                    || args.has("city") && !args.path("city").isTextual()) throw new IOException();
            String address = args.path("address").asText().strip();
            String city = args.path("city").asText("").strip();
            if (address.isEmpty() || address.length() > 512 || city.length() > 80) throw new IOException();
            Map<String,String> params = new LinkedHashMap<>();
            params.put("address", address);
            if (!city.isEmpty()) params.put("city", city);
            JsonNode raw = query.get("/v3/geocode/geo", params, 3_000, gate);
            if (raw == null || !"1".equals(raw.path("status").asText())
                    || !raw.path("geocodes").isArray() || raw.path("geocodes").size() > 20) throw new IOException();
            var result = JSON.createObjectNode().put("status","1");
            var geocodes = result.putArray("geocodes");
            for (JsonNode item : raw.path("geocodes")) {
                if (!item.isObject()) throw new IOException();
                var code = geocodes.addObject();
                for (String field : List.of("formatted_address","country","province","city","district",
                        "township","street","number","adcode","location","level")) {
                    JsonNode value = item.get(field);
                    if (value != null && (value.isTextual() || value.isArray() && value.isEmpty())) {
                        if (value.isTextual() && value.asText().length() > 1024) throw new IOException();
                        code.set(field,value);
                    }
                }
            }
            return result.toString();
        } catch (Exception error) {
            StageGate.Revoked.rethrow(error);
            // Map exceptions can contain credential-bearing URLs or the source address.
            throw new ToolFailure("AMap geocode unavailable");
        }
    }

    static AmapRoutePreview from(String endpoint) {
        HttpUrl mcp = HttpUrl.parse(endpoint == null ? "" : endpoint);
        if (mcp == null || !mcp.isHttps() || !"mcp.amap.com".equals(mcp.host()) || mcp.port() != 443
                || !mcp.username().isEmpty() || !mcp.password().isEmpty()) return null;
        List<String> keys = mcp.queryParameterValues("key");
        if (keys.size() != 1 || keys.getFirst() == null || keys.getFirst().isBlank()) return null;
        String key = keys.getFirst();
        return new AmapRoutePreview(Clock.systemUTC(), new WebQuery() {
          @Override public JsonNode get(String path, Map<String, String> params) throws IOException {
              return send(TURN_HTTP, path, params, 3_000, StageGate.OPEN);
          }
          @Override public JsonNode get(String path, Map<String, String> params, long timeoutMs, StageGate gate) throws IOException {
              return send(TURN_HTTP, path, params, timeoutMs, gate);
          }
          private JsonNode send(OkHttpClient client, String path, Map<String, String> params,
                                long timeoutMs, StageGate gate) throws IOException {
            var url = WEB.newBuilder().encodedPath(path).addQueryParameter("key", key);
            params.forEach(url::addQueryParameter);
            var request = new okhttp3.Request.Builder().url(url.build()).tag(StageGate.class, gate).build();
            var call = client.newCall(request);
            call.timeout().timeout(Math.max(1, Math.min(3_000, timeoutMs)), java.util.concurrent.TimeUnit.MILLISECONDS);
            gate.start();
            try (var registration = TurnMapHttp.register(gate, call); var response = call.execute()) {
                if (!response.isSuccessful() || response.body() == null) throw new IOException("AMap request failed");
                return JSON.readTree(response.body().byteStream());
            }
          }
        });
    }

    /** Called on the dedicated bounded location pool, never on the WebSocket thread. */
    com.autovoice.server.businesscatalog.context.RequestLocation enrichLocation(
            com.autovoice.server.businesscatalog.context.RequestLocation input, long deadlineNanos, String requestId, StageGate gate) {
        if (input == null || input.ageAt(clock.millis()) > com.autovoice.server.businesscatalog.context.RequestLocation.MAX_AGE_MS) return input;
        WebQuery boundedQuery = (path, params) -> {
            long remaining = deadlineNanos - System.nanoTime();
            String stage = path.endsWith("/convert") ? "coordinate_conversion" : "reverse_geocode";
            String status = "transport_error";
            try {
                if (remaining <= 0 || Thread.currentThread().isInterrupted()) {
                    status = "deadline";
                    throw new IOException("location deadline reached");
                }
                JsonNode response = query.get(path, params,
                        Math.max(1, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remaining)), gate);
                String code = response == null ? "" : response.path("infocode").asText("");
                status = code.matches("[0-9]{5}") ? code : "unknown_response";
                return response;
            } finally {
                LOG.info("amap_location requestId={} stage={} status={}", requestId, stage, status);
            }
        };
        var key = new LocationKey(input.latitude(), input.longitude(), input.coordinateSystem(), input.capturedAtEpochMs());
        synchronized (locationCache) {
            locationCache.values().removeIf(value -> value.expiresAt <= clock.millis());
            LocationValue cached = locationCache.get(key);
            if (cached != null) {
                LOG.info("amap_location requestId={} stage=cache cityResolved={}", requestId, cached.city != null);
                return input.enriched(cached.latitude, cached.longitude, cached.city);
            }
        }
        Double lat = input.amapLatitude(), lon = input.amapLongitude();
        String city = null;
        try {
            List<Coordinate> points = new ArrayList<>(List.of(new Coordinate(input.latitude(), input.longitude(),
                    CoordinateSystem.valueOf(input.coordinateSystem()))));
            convertGps(points, boundedQuery);
            Coordinate point = points.getFirst();
            lat = point.latitude();
            lon = point.longitude();
            JsonNode response = boundedQuery.get("/v3/geocode/regeo", Map.of("location", format(point),
                    "extensions", "base", "radius", "1000"));
            if (response != null && "1".equals(response.path("status").asText())) {
                JsonNode address = response.path("regeocode").path("addressComponent");
                String candidate = address.path("city").isTextual() ? address.path("city").asText().strip() : "";
                if (candidate.isBlank()) {
                    String province = address.path("province").asText();
                    if (java.util.Set.of("北京市", "上海市", "天津市", "重庆市").contains(province)) candidate = province;
                }
                if (candidate.matches("[\\p{IsHan}A-Za-z· -]{2,64}")) city = candidate;
            }
        } catch (IOException | RuntimeException ignored) {
            StageGate.Revoked.rethrow(ignored);
            // AMap exceptions may contain both credential-bearing URLs and private coordinates.
        }
        gate.start();
        synchronized (locationCache) {
            if (locationCache.size() >= 256) locationCache.remove(locationCache.keySet().iterator().next());
            locationCache.put(key, new LocationValue(lat, lon, city, clock.millis() + (city == null ? 5_000 : 60_000)));
        }
        return input.enriched(lat, lon, city);
    }

    Result preview(Request request) {
        return preview(request, StageGate.OPEN);
    }

    Result preview(Request request, StageGate gate) {
        if (request.origin() == null) return Result.failure(request.operationId(), Status.ORIGIN_REQUIRED);
        try {
            List<Coordinate> points = new ArrayList<>();
            points.add(request.origin());
            points.addAll(request.waypoints());
            points.add(request.destination());
            convertGps(points, (path, params) -> query.get(path, params, 3_000, gate));

            Coordinate origin = points.getFirst();
            Coordinate destination = points.getLast();
            List<Coordinate> waypoints = List.copyOf(points.subList(1, points.size() - 1));
            Map<String, String> params = new LinkedHashMap<>();
            params.put("origin", format(origin));
            params.put("destination", format(destination));
            params.put("show_fields", "cost");
            params.put("strategy", strategy(request.preference()));
            if (!waypoints.isEmpty()) {
                params.put("waypoints", waypoints.stream().map(AmapRoutePreview::format).collect(Collectors.joining(";")));
            }

            JsonNode response = query.get("/v5/direction/driving", params, 3_000, gate);
            if (response == null || !"1".equals(response.path("status").asText())) {
                return Result.failure(request.operationId(), Status.UNAVAILABLE);
            }
            JsonNode paths = response.path("route").path("paths");
            if (!paths.isArray() || paths.isEmpty()) return Result.failure(request.operationId(), Status.NO_ROUTE);

            String routeSetId = UUID.randomUUID().toString();
            List<Estimate> estimates = new ArrayList<>();
            for (JsonNode path : paths) {
                if (!path.isObject()) continue;
                JsonNode cost = path.path("cost");
                Long distance = integer(path.path("distance"));
                Long duration = integer(cost.path("duration"));
                Double toll = decimal(cost.path("tolls"));
                if (distance == null && duration == null && toll == null) continue;
                estimates.add(new Estimate(routeSetId + ":" + (estimates.size() + 1), distance, duration, toll));
                if (estimates.size() == 5) break;
            }
            if (estimates.isEmpty()) return Result.failure(request.operationId(), Status.NO_ROUTE);
            return new Result(request.operationId(), Status.OK, routeSetId, clock.millis(), "AMAP_WEB",
                    origin, destination, waypoints, request.preference(), List.copyOf(estimates));
        } catch (IOException | RuntimeException ignored) {
            StageGate.Revoked.rethrow(ignored);
            // Downstream exceptions can contain credential-bearing URLs or user coordinates.
            return Result.failure(request.operationId(), Status.UNAVAILABLE);
        }
    }

    private static void convertGps(List<Coordinate> points, WebQuery query) throws IOException {
        List<Integer> indices = new ArrayList<>();
        List<String> gps = new ArrayList<>();
        for (int i = 0; i < points.size(); i++) {
            Coordinate point = points.get(i);
            if (point.coordinateSystem() == CoordinateSystem.WGS84) {
                indices.add(i);
                gps.add(format(point));
            }
        }
        if (gps.isEmpty()) return;
        JsonNode response = query.get("/v3/assistant/coordinate/convert",
                Map.of("locations", String.join("|", gps), "coordsys", "gps"));
        if (response == null || !"1".equals(response.path("status").asText())) throw new IOException("conversion failed");
        String[] values = response.path("locations").asText("").split(";", -1);
        if (values.length != indices.size()) throw new IOException("conversion count mismatch");
        for (int i = 0; i < values.length; i++) {
            String[] lonLat = values[i].split(",", -1);
            if (lonLat.length != 2) throw new IOException("invalid converted point");
            points.set(indices.get(i), new Coordinate(Double.parseDouble(lonLat[1]),
                    Double.parseDouble(lonLat[0]), CoordinateSystem.GCJ02));
        }
    }

    private static String format(Coordinate coordinate) {
        return coordinateNumber(coordinate.longitude()) + "," + coordinateNumber(coordinate.latitude());
    }

    private static String coordinateNumber(double value) {
        return BigDecimal.valueOf(value).setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private static String strategy(Preference preference) {
        return switch (preference) {
            case DEFAULT -> "32";
            case AVOID_CONGESTION -> "33";
            case PREFER_HIGHWAYS -> "34";
            case AVOID_HIGHWAYS -> "35";
            case LESS_TOLLS -> "36";
            case FASTEST -> "38";
        };
    }

    private static Long integer(JsonNode value) {
        try {
            long number = Long.parseLong(value.asText());
            return number >= 0 ? number : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Double decimal(JsonNode value) {
        try {
            double number = Double.parseDouble(value.asText());
            return Double.isFinite(number) && number >= 0 ? number : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
