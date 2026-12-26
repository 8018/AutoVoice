package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.autovoice.server.navigationcap.NavigationSearchCriteria.compact;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.isRootAirport;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.railStationName;

/**
 * Pure POI/geocode parsing, ranking, coordinate validation, and model records for navigation tool resolution.
 */
final class NavigationPoiParsingSupport {
    private static final ObjectMapper JSON = new ObjectMapper();
    static final double MAX_GENERIC_RAIL_DISTANCE_KM = 50;
    private static final Pattern LOCATION = Pattern.compile(
            "(?<![0-9.])((?:7[3-9]|[89]\\d|1[0-3]\\d|140)(?:\\.\\d+)?)\\s*,\\s*"
                    + "((?:[0-5]?\\d)(?:\\.\\d+)?)(?![0-9.])");

    private NavigationPoiParsingSupport() { }

    record CandidateKey(String name, long lat, long lon) {
        static CandidateKey from(Candidate candidate) {
            return new CandidateKey(compact(candidate.name()), Math.round(candidate.lat() * 100_000),
                    Math.round(candidate.lon() * 100_000));
        }
    }

    record SourceEvidence(String provider, String url, String quote, String field, long retrievedAt) {
        static SourceEvidence from(JsonNode node) {
            return new SourceEvidence(firstText(node, "sourceProvider"), firstText(node, "sourceUrl"),
                    firstText(node, "evidenceQuote"), firstText(node, "evidenceField"), node.path("retrievedAt").asLong(0));
        }

        boolean valid(String name, String address) {
            if (!"deepseek_search".equals(provider) || retrievedAt <= 0 || quote.length() > 600
                    || !Set.of("content", "snippet", "summary").contains(field)
                    || name.isBlank() || address.isBlank() || !quote.contains(name) || !quote.contains(address)) {
                return false;
            }
            try {
                var uri = java.net.URI.create(url);
                return Set.of("https", "http").contains(uri.getScheme()) && uri.getHost() != null
                        && uri.getUserInfo() == null;
            } catch (IllegalArgumentException error) {
                return false;
            }
        }
    }

    record Place(String name, String address, String city, String district, String id, String alias,
                 SourceEvidence source) {
        Place(String name, String address) { this(name, address, "", "", "", "", null); }
        boolean hasWebEvidence() { return source != null && source.valid(name, address); }
        String key() { return id.isBlank() ? compact(name) : id; }
    }

    record Candidate(String name, double lat, double lon, String address, String city, String district,
                     String category, String alias, Instant retrievedAt, String level, SourceEvidence source) {
        Candidate(String name, double lat, double lon, String address, String city, String district,
                  String category, String alias, Instant retrievedAt) {
            this(name, lat, lon, address, city, district, category, alias, retrievedAt, "", null);
        }

        Candidate(String name, double lat, double lon, String address) {
            this(name, lat, lon, address, "", "", "", "", Instant.now());
        }
    }

    static List<Candidate> mergeAirportCandidates(List<Candidate> nearby, List<Candidate> citywide) {
        LinkedHashMap<String, Candidate> merged = new LinkedHashMap<>();
        for (Candidate candidate : nearby) putPreferredAirport(merged, candidate);
        for (Candidate candidate : citywide) putPreferredAirport(merged, candidate);
        return List.copyOf(merged.values());
    }

    static void putPreferredAirport(Map<String, Candidate> merged, Candidate candidate) {
        if (airportAccessory(candidate.name())) return;
        String key = airportKey(candidate.name());
        Candidate existing = merged.get(key);
        if (existing == null || isRootAirport(candidate.name()) && !isRootAirport(existing.name())) {
            merged.put(key, candidate);
        }
    }

    static List<Place> mergePlaces(List<Place> preferred, List<Place> fallback, int limit) {
        LinkedHashMap<String, Place> merged = new LinkedHashMap<>();
        for (Place place : preferred) merged.putIfAbsent(place.key(), place);
        for (Place place : fallback) merged.putIfAbsent(place.key(), place);
        return merged.values().stream().limit(limit).toList();
    }

    static boolean airportAccessory(String name) {
        return name.matches(".*(停车场|停车楼|酒店|宾馆|货运|航空物流|售票|办公室|公司).*");
    }

    static List<Candidate> rankAirports(List<Candidate> candidates, String location) {
        final double[] origin = parseLocation(location);
        return candidates.stream().sorted(Comparator
                .comparingInt((Candidate point) -> isRootAirport(point.name())
                        ? (point.name().contains("国际机场") ? 0 : 1) : 2)
                .thenComparingDouble(point -> origin == null ? 0 : distanceScore(origin, point)))
                .toList();
    }

    static double[] parseLocation(String location) {
        try {
            String[] parts = location.split(",");
            if (parts.length == 2) {
                double lon = Double.parseDouble(parts[0]), lat = Double.parseDouble(parts[1]);
                if (Double.isFinite(lon) && Double.isFinite(lat) && Math.abs(lon) <= 180 && Math.abs(lat) <= 90) {
                    return new double[]{lon, lat};
                }
            }
        } catch (NumberFormatException ignored) { }
        return null;
    }

    static boolean usableRail(Candidate point, double[] origin) {
        return railStationName(point.name()) && validCoordinates(point)
                && withinRadius(origin, point, (int) (MAX_GENERIC_RAIL_DISTANCE_KM * 1000));
    }

    static boolean withinRadius(double[] origin, Candidate point, int radiusMeters) {
        return origin == null || 2 * 6_371_000 * Math.asin(Math.min(1, Math.sqrt(distanceScore(origin, point))))
                <= radiusMeters;
    }

    static double distanceScore(double[] origin, Candidate point) {
        double a = Math.toRadians(origin[1]), b = Math.toRadians(point.lat());
        return Math.pow(Math.sin((b - a) / 2), 2) + Math.cos(a) * Math.cos(b)
                * Math.pow(Math.sin(Math.toRadians(point.lon() - origin[0]) / 2), 2);
    }

    static String airportKey(String name) {
        String value = compact(name);
        int airport = value.indexOf("机场");
        return airport < 0 ? value : value.substring(0, airport + 2);
    }

    static String arguments(FunctionTool tool, Map<String, Object> values) {
        try {
            JsonNode properties = JSON.readTree(tool.parametersJson()).path("properties");
            ObjectNode args = JSON.createObjectNode();
            for (Map.Entry<String, Object> entry : values.entrySet()) {
                if (!properties.isObject() || properties.has(entry.getKey())) {
                    if (entry.getValue() instanceof String text && text.isBlank()) continue;
                    if ("string".equals(properties.path(entry.getKey()).path("type").asText())) {
                        args.put(entry.getKey(), String.valueOf(entry.getValue()));
                    } else {
                        args.set(entry.getKey(), JSON.valueToTree(entry.getValue()));
                    }
                }
            }
            return JSON.writeValueAsString(args);
        } catch (Exception e) {
            throw new ToolFailure("cannot adapt arguments for " + tool.name(), e);
        }
    }

    static List<Candidate> candidates(String raw, int limit) {
        List<Candidate> out = new ArrayList<>();
        JsonNode parsed = parseEmbeddedJson(raw);
        if (parsed != null) collectCandidates(parsed, "", "", out, limit, Instant.now());
        if (out.isEmpty()) {
            Matcher matcher = LOCATION.matcher(raw == null ? "" : raw);
            while (matcher.find() && out.size() < limit) {
                out.add(new Candidate("", Double.parseDouble(matcher.group(2)),
                        Double.parseDouble(matcher.group(1)), ""));
            }
        }
        return out;
    }

    private static void collectCandidates(JsonNode node, String inheritedName, String inheritedAddress,
                                          List<Candidate> out, int limit, Instant retrievedAt) {
        if (out.size() >= limit) return;
        if (node.isObject()) {
            String foundName = firstText(node, "name", "poiname", "title");
            String foundAddress = firstText(node, "address", "formatted_address", "adname");
            String name = foundName.isBlank() ? inheritedName : foundName;
            String address = foundAddress.isBlank() ? inheritedAddress : foundAddress;
            double[] point = point(node);
            if (point != null) {
                out.add(new Candidate(name, point[1], point[0], address,
                        firstText(node, "cityname", "city"), firstText(node, "adname", "district"),
                        foundName.isBlank() ? "" : firstText(node, "type"),
                        foundName.isBlank() ? "" : firstText(node, "alias"), retrievedAt,
                        firstText(node, "level"), null));
            }
            String finalName = name;
            String finalAddress = address;
            node.elements().forEachRemaining(child ->
                    collectCandidates(child, finalName, finalAddress, out, limit, retrievedAt));
        } else if (node.isArray()) {
            node.forEach(child -> collectCandidates(child, inheritedName, inheritedAddress, out, limit, retrievedAt));
        }
    }

    static double[] point(JsonNode node) {
        JsonNode location = node.path("location");
        if (location.isTextual() && location.asText().contains(",")) {
            try {
                String[] pair = location.asText().replaceAll("\\s", "").split(",");
                return new double[]{Double.parseDouble(pair[0]), Double.parseDouble(pair[1])};
            } catch (RuntimeException ignored) {
                // Try explicit fields below.
            }
        }
        JsonNode lon = node.has("lon") ? node.path("lon") : node.path("longitude");
        JsonNode lat = node.has("lat") ? node.path("lat") : node.path("latitude");
        return lon.isNumber() && lat.isNumber() ? new double[]{lon.asDouble(), lat.asDouble()} : null;
    }

    static List<Place> places(String raw, int limit) {
        JsonNode parsed = parseEmbeddedJson(raw);
        if (parsed == null) return List.of();
        LinkedHashSet<Place> out = new LinkedHashSet<>();
        collectPlaces(parsed, out, limit, false);
        return out.stream().limit(limit).toList();
    }

    private static void collectPlaces(JsonNode node, Set<Place> out, int limit, boolean inheritedWebSource) {
        if (out.size() >= limit) return;
        if (node.isObject()) {
            boolean webSource = inheritedWebSource
                    || "deepseek_search".equals(firstText(node, "provider", "sourceProvider"));
            String name = firstText(node, "name", "poiname", "title");
            String address = firstText(node, "address", "formatted_address");
            if (!name.isBlank()) {
                out.add(new Place(name, address, firstText(node, "cityname", "city"),
                        firstText(node, "adname", "district"), firstText(node, "id"), firstText(node, "alias"),
                        webSource ? SourceEvidence.from(node) : null));
            }
            node.elements().forEachRemaining(child -> collectPlaces(child, out, limit, webSource));
        } else if (node.isArray()) {
            node.forEach(child -> collectPlaces(child, out, limit, inheritedWebSource));
        }
    }

    static JsonNode parseEmbeddedJson(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return JSON.readTree(raw);
        } catch (Exception ignored) {
            int object = raw.indexOf('{');
            int array = raw.indexOf('[');
            int start = object < 0 ? array : array < 0 ? object : Math.min(object, array);
            int end = Math.max(raw.lastIndexOf('}'), raw.lastIndexOf(']'));
            if (start >= 0 && end > start) {
                try {
                    return JSON.readTree(raw.substring(start, end + 1));
                } catch (Exception ignoredAgain) {
                    return null;
                }
            }
            return null;
        }
    }

    static String firstText(JsonNode node, String... names) {
        for (String name : names) {
            if (node.path(name).isValueNode() && !node.path(name).isNull() && !node.path(name).asText().isBlank()) {
                return node.path(name).asText();
            }
        }
        return "";
    }

    static String firstTextDeep(JsonNode node, String... names) {
        if (node == null) return "";
        if (node.isObject()) {
            String direct = firstText(node, names);
            if (!direct.isBlank()) return direct;
            for (JsonNode child : node) {
                String nested = firstTextDeep(child, names);
                if (!nested.isBlank()) return nested;
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                String nested = firstTextDeep(child, names);
                if (!nested.isBlank()) return nested;
            }
        }
        return "";
    }

    static JsonNode findPoiById(JsonNode node, String id) {
        if (node == null) return null;
        if (node.isObject() && id.equals(firstText(node, "id"))) return node;
        if (node.isContainerNode()) {
            for (JsonNode child : node) {
                JsonNode match = findPoiById(child, id);
                if (match != null) return match;
            }
        }
        return null;
    }

    static Candidate fromGeocode(Place place, Candidate point) {
        return new Candidate(place.name(), point.lat(), point.lon(), place.address(), point.city(), point.district(),
                "", "", point.retrievedAt(), point.level(), place.source());
    }

    /** Web discovery has no map POI identity. A same-city point alone cannot verify its name/address. */
    static boolean acceptsSourceGeocode(Place place, Candidate point) {
        if (place.source() == null) return true; // Existing map POI semantics are unchanged.
        if (!place.hasWebEvidence() || !validCoordinates(point)) return false;
        String expectedCity = compact(place.city()).replaceFirst("市$", "");
        String actualCity = compact(point.city()).replaceFirst("市$", "");
        if (!expectedCity.isBlank() && (!actualCity.isBlank() ? !expectedCity.equals(actualCity)
                : !compact(point.address()).contains(expectedCity + "市"))) return false;
        String district = sourceDistrict(place);
        if (!district.isBlank() && (!point.district().isBlank() ? !district.equals(compact(point.district()))
                : !compact(point.address()).contains(district))) return false;

        String level = compact(point.level());
        if (Set.of("国家", "省", "省份", "市", "城市", "区", "县", "区县", "乡镇", "村庄", "道路").contains(level)) {
            return false;
        }
        String expectedName = compact(place.name());
        String actualIdentity = compact(point.name() + point.address());
        for (String accessory : List.of("公交", "地铁", "停车", "售票", "入口", "出口")) {
            if (!expectedName.contains(accessory) && actualIdentity.contains(accessory)) return false;
        }
        if (expectedName.endsWith("站") && !expectedName.contains("地铁") && level.equals("公交地铁站点")) return false;

        String streetNumber = sourceStreetNumber(place.address());
        if (!streetNumber.isBlank() && streetNumber.equals(sourceStreetNumber(point.address()))) return true;
        // AMap's precise POI response can omit a street number. Require the original full name,
        // a POI-level point, and the already checked city/district; never accept a bus-stop suffix.
        return Set.of("兴趣点", "火车站", "机场").contains(level)
                && (expectedName.equals(compact(point.name())) || compact(point.address()).endsWith(expectedName));
    }

    private static String sourceDistrict(Place place) {
        if (!place.district().isBlank()) return compact(place.district());
        var matcher = Pattern.compile("([^省市区县]{1,10}[区县])").matcher(compact(place.address()));
        return matcher.find() ? matcher.group(1) : "";
    }

    private static String sourceStreetNumber(String address) {
        var matcher = Pattern.compile("([^省市区县镇乡（）()]{1,50}(?:大道|大街|路|街|巷|弄|胡同))[0-9]+(?:-[0-9]+)?号")
                .matcher(compact(address));
        return matcher.find() ? matcher.group() : "";
    }

    static boolean validCoordinates(Candidate candidate) {
        return Double.isFinite(candidate.lat()) && Double.isFinite(candidate.lon())
                && Math.abs(candidate.lat()) <= 90 && Math.abs(candidate.lon()) <= 180;
    }

    static Set<CandidateKey> candidateKeys(JsonNode candidates) {
        Set<CandidateKey> keys = new LinkedHashSet<>();
        if (candidates.isArray()) {
            for (JsonNode candidate : candidates) {
                if (keys.size() >= 150) break;
                String name = candidate.path("poiname").asText("");
                if (name.isBlank() || !candidate.path("lat").isNumber() || !candidate.path("lon").isNumber()) continue;
                var parsed = new Candidate(name, candidate.path("lat").asDouble(),
                        candidate.path("lon").asDouble(), "");
                if (validCoordinates(parsed)) keys.add(CandidateKey.from(parsed));
            }
        }
        return keys;
    }
}
