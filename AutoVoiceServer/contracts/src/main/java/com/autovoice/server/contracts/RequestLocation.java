package com.autovoice.server.contracts;

import java.util.Map;

/** Immutable, request-owned position. Only server enrichment may supply city/AMap coordinates. */
public record RequestLocation(double latitude, double longitude, String coordinateSystem,
        long capturedAtEpochMs, long ageMs, Double accuracyMeters, String source, long receivedAtMs,
        Double amapLatitude, Double amapLongitude, String city) {
    public static final long MAX_AGE_MS = 86_400_000;
    public static final long NEARBY_AGE_MS = 120_000;
    private static final long MAX_DEVICE_CLOCK_LEAD_MS = 1_000;
    public static final String ATTR = "locationContext";

    /** A server-supplied Clock makes location age and expiry consistent across a replay. */
    public static long now(SessionContext context) {
        return context != null && context.attrs().get("requestClock") instanceof java.time.Clock clock
                ? clock.millis() : System.currentTimeMillis();
    }

    public static RequestLocation from(SessionContext context) {
        return context != null && context.attrs().get(ATTR) instanceof RequestLocation location ? location : null;
    }

    /** A present but malformed modern object never falls back to unversioned coordinates. */
    public static SessionContext replace(SessionContext context, Map<String, Object> payload, long now) {
        RequestLocation location = null;
        if (payload.containsKey(ATTR)) {
            if (payload.get(ATTR) instanceof Map<?, ?> fields) location = parse(fields, now);
        } else if (validCoordinate(payload.get("latitude"), 90) && validCoordinate(payload.get("longitude"), 180)) {
            double lat = ((Number) payload.get("latitude")).doubleValue();
            double lon = ((Number) payload.get("longitude")).doubleValue();
            // Retain the historical unversioned AMap coordinate convention; age/accuracy were not supplied.
            location = new RequestLocation(lat, lon, "GCJ02", now, 0, null, "legacy", now, lat, lon, null);
        }
        return attach(context, location);
    }

    public static SessionContext attach(SessionContext context, RequestLocation location) {
        boolean legacy = location != null && "legacy".equals(location.source);
        return context.withAttr(ATTR, location).withAttr("latitude", legacy ? location.latitude : null)
                .withAttr("longitude", legacy ? location.longitude : null);
    }

    public static RequestLocation parse(Map<?, ?> fields, long now) {
        if (!integer(fields.get("version")) || ((Number) fields.get("version")).longValue() != 1
                || !validCoordinate(fields.get("latitude"), 90) || !validCoordinate(fields.get("longitude"), 180)
                || !("WGS84".equals(fields.get("coordinateSystem")) || "GCJ02".equals(fields.get("coordinateSystem")))
                || !("live".equals(fields.get("source")) || "cached".equals(fields.get("source")))
                || !integer(fields.get("capturedAtEpochMs")) || !integer(fields.get("ageMs"))
                || !(fields.get("accuracyMeters") instanceof Number accuracy)
                || !Double.isFinite(accuracy.doubleValue()) || accuracy.doubleValue() < 0 || accuracy.doubleValue() > 500) return null;
        long captured = ((Number) fields.get("capturedAtEpochMs")).longValue();
        long age = ((Number) fields.get("ageMs")).longValue();
        if (captured <= 0 || captured - now > MAX_DEVICE_CLOCK_LEAD_MS || age < 0
                || age > MAX_AGE_MS || now - captured > MAX_AGE_MS) return null;
        age = Math.max(age, now - captured);
        double lat = ((Number) fields.get("latitude")).doubleValue();
        double lon = ((Number) fields.get("longitude")).doubleValue();
        String crs = (String) fields.get("coordinateSystem");
        return new RequestLocation(lat, lon, crs, captured, age, accuracy.doubleValue(),
                (String) fields.get("source"), now,
                "GCJ02".equals(crs) ? lat : null, "GCJ02".equals(crs) ? lon : null, null);
    }

    private static boolean integer(Object value) {
        return value instanceof Number n && Double.isFinite(n.doubleValue())
                && n.doubleValue() >= 0 && n.doubleValue() <= Long.MAX_VALUE
                && n.doubleValue() == n.longValue();
    }
    private static boolean validCoordinate(Object value, double maximum) {
        return value instanceof Number n && Double.isFinite(n.doubleValue()) && Math.abs(n.doubleValue()) <= maximum;
    }
    public long ageAt(long now) { return ageMs + Math.max(0, now - receivedAtMs); }
    public boolean nearbyUsable(long now) { return ageAt(now) <= NEARBY_AGE_MS; }
    public String nearbyLocation(long now) {
        return nearbyUsable(now) && amapLatitude != null && amapLongitude != null
                ? amapLongitude + "," + amapLatitude : null;
    }
    public String referenceCity(long now) { return ageAt(now) <= MAX_AGE_MS ? city : null; }
    public static String nearbyLocation(SessionContext context) {
        RequestLocation location = from(context);
        if (location != null) return location.nearbyLocation(now(context));
        // Compatibility for internal callers predating the gateway's per-request parser.
        if (context == null || context.attrs().containsKey(ATTR)) return null;
        Object lat = context.attrs().get("latitude"), lon = context.attrs().get("longitude");
        return validCoordinate(lat, 90) && validCoordinate(lon, 180)
                ? ((Number) lon).doubleValue() + "," + ((Number) lat).doubleValue() : null;
    }
    public RequestLocation enriched(Double lat, Double lon, String resolvedCity) {
        return new RequestLocation(latitude, longitude, coordinateSystem, capturedAtEpochMs, ageMs,
                accuracyMeters, source, receivedAtMs, lat, lon, resolvedCity);
    }

    /** Position is model context, never an assertion of a fresh route origin. */
    public static String planningPolicy(SessionContext context) {
        RequestLocation location = from(context);
        if (location == null) return "\n本次请求没有有效位置上下文，城市未知。不得沿用前次设备位置或猜测当前城市。用户明确城市优先。";
        long now = now(context);
        String city = location.referenceCity(now);
        return "\n本次位置上下文：来源=" + location.source + "，坐标系=" + location.coordinateSystem
                + "，位置年龄毫秒=" + location.ageAt(now) + "，精度米="
                + (location.accuracyMeters == null ? "未知" : location.accuracyMeters)
                + "，采集时间=" + location.capturedAtEpochMs + "。反向地理编码城市=" + (city == null ? "未知" : city)
                + "。这是最后已知位置参考；用户明确指定的城市或目的地优先。不得把参考城市当作用户选择的目的地。"
                + "用户未指定城市时，可用反向地理编码参考城市查城市级地点或规划攻略，并明确说明是最后已知城市，不是当前附近。"
                + "resolve_navigation的city只填用户明确说出的城市，参考城市由服务端独立绑定，不要复制进city。"
                + (location.nearbyLocation(now) == null
                    ? "位置不可用于当前附近搜索，但参考城市已知时，用户找附近地点也应直接调用resolve_navigation做该城市的城市级查询，"
                        + "无需再询问是否使用已提供的参考城市；返回时明确只是最后已知城市，不承诺距离近或仍在该城市。参考城市也未知时询问用户。"
                    : "用户搜索附近地点时，直接调用resolve_navigation使用服务端绑定的新鲜GCJ02位置。即使反向地理编码城市未知，也无需询问城市。")
                + "缓存位置不能作为路线起点；精确路线仍需设备提供符合时效及精度要求的新起点。不得从坐标猜城市。";
    }
    /** Never expose coordinates in incidental record logging. */
    @Override public String toString() { return "RequestLocation[redacted]"; }
}
