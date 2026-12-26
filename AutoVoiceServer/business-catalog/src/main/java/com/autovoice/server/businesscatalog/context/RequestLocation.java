package com.autovoice.server.businesscatalog.context;

import com.autovoice.server.contracts.SessionContext;

import java.util.Map;

/** Immutable, request-owned position. Only server enrichment may supply city/AMap coordinates. */
public record RequestLocation(double latitude, double longitude, String coordinateSystem,
        long capturedAtEpochMs, long ageMs, Double accuracyMeters, String source, long receivedAtMs,
        Double amapLatitude, Double amapLongitude, String city) implements SessionContext.Attribute {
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

    /** Never expose coordinates in incidental record logging. */
    @Override public String toString() { return "RequestLocation[redacted]"; }
}
