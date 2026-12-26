package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Actual facade: web evidence cannot rename an unrelated map point or certify unavailable fields. */
class DeepSeekGeocodeEvidenceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long RETRIEVED = 1_795_622_400_000L;
    private static final String STATION_ADDRESS = "北京市丰台区永外大街车站路12号";
    private static final String BRAND_ADDRESS = "北京市朝阳区三里屯路19号";
    private static final String BRAND_NAME = "星巴克(三里屯店)";

    @Test void brandOnlyUsesVerifiedNameAndPreservesActualWebProvenance() throws Exception {
        var calls = new ArrayList<String>();
        var result = resolve(BRAND_NAME, BRAND_ADDRESS, "{\"brand\":\"星巴克\"}",
                geo("北京市朝阳区三里屯路19号", "门址", "北京市", "朝阳区", "116.454,39.934"), calls);
        var candidate = candidates(result).get(0);
        assertNotNull(candidate);
        assertEquals(BRAND_NAME, candidate.path("poiname").asText());
        var evidence = candidate.path("conditionEvidence").get(0);
        assertEquals("deepseek_search", evidence.path("source").asText());
        assertEquals("name", evidence.path("field").asText());
        assertEquals("https://example.org/public-places", evidence.path("sourceUrl").asText());
        assertEquals(BRAND_NAME + " 地址：" + BRAND_ADDRESS, evidence.path("evidenceQuote").asText());
        assertEquals("content", evidence.path("evidenceField").asText());
        assertEquals(Instant.ofEpochMilli(RETRIEVED).toString(), evidence.path("retrievedAt").asText());
        assertFalse(candidate.toString().contains("amap_poi"));
        assertFalse(candidate.path("matchSummary").asText().contains("高德"));
        assertEquals(List.of("maps_text_search", "maps_geo"), calls);
    }

    @Test void brandDoesNotMakeCategoryAliasOrDynamicAttributesKnown() throws Exception {
        for (String constraint : List.of(
                "{\"brand\":\"星巴克\",\"category\":\"咖啡厅\"}",
                "{\"brand\":\"星巴克\",\"alias\":\"小绿杯\"}",
                "{\"brand\":\"星巴克\",\"openNow\":true}",
                "{\"brand\":\"星巴克\",\"feature\":\"有停车位\"}")) {
            var calls = new ArrayList<String>();
            var result = resolve(BRAND_NAME, BRAND_ADDRESS, constraint,
                    geo("北京市朝阳区三里屯路19号", "门址", "北京市", "朝阳区", "116.454,39.934"), calls);
            assertTrue(result.path("blocked").asBoolean());
            assertFalse(calls.contains("maps_geo"));
        }
    }

    @Test void brandMismatchCannotBeGeocodedIntoRequestedBrand() throws Exception {
        var calls = new ArrayList<String>();
        var result = resolve("其他咖啡店", BRAND_ADDRESS, "{\"brand\":\"星巴克\"}",
                geo("北京市朝阳区三里屯路19号", "门址", "北京市", "朝阳区", "116.454,39.934"), calls);
        assertTrue(candidates(result).isEmpty());
        assertFalse(calls.contains("maps_geo"));
    }

    @Test void namedStationCannotInheritBusStopCoordinates() throws Exception {
        var result = resolve("北京南站", STATION_ADDRESS, "{}",
                geo("北京市丰台区北京南站(公交站)", "公交地铁站点", "北京市", "丰台区", "116.378,39.865"), new ArrayList<>());
        assertTrue(candidates(result).isEmpty());
    }

    @Test void sameCityDifferentStreetIsNotEvidenceForSourcePlace() throws Exception {
        var result = resolve("北京南站", STATION_ADDRESS, "{}",
                geo("北京市丰台区莲花池东路118号", "门址", "北京市", "丰台区", "116.321,39.895"), new ArrayList<>());
        assertTrue(candidates(result).isEmpty());
    }

    @Test void streetNameSuffixCannotMatchAnotherStreetWithAnExtraPrefix() throws Exception {
        for (String[] pair : List.of(new String[]{"三里屯路19号", "北三里屯路19号"},
                new String[]{"中山路12号", "新中山路12号"})) {
            var result = resolve(BRAND_NAME, "北京市朝阳区" + pair[0], "{\"brand\":\"星巴克\"}",
                    geo("北京市朝阳区" + pair[1], "门址", "北京市", "朝阳区", "116.454,39.934"), new ArrayList<>());
            assertTrue(candidates(result).isEmpty(), pair[0] + " is not " + pair[1]);
        }
    }

    @Test void administrativeCentroidAndWrongDistrictCannotPassAddressMatch() throws Exception {
        for (String response : List.of(
                geo(STATION_ADDRESS, "区县", "北京市", "丰台区", "116.378,39.865"),
                geo("北京市东城区永外大街车站路12号", "门址", "北京市", "东城区", "116.378,39.865"))) {
            assertTrue(candidates(resolve("北京南站", STATION_ADDRESS, "{}", response, new ArrayList<>())).isEmpty());
        }
    }

    @Test void exactSourceStreetNumberAndDistrictCanResolveCoordinates() throws Exception {
        assertEquals(1, candidates(resolve("北京南站", STATION_ADDRESS, "{}",
                geo(STATION_ADDRESS, "门址", "北京市", "丰台区", "116.378,39.865"), new ArrayList<>())).size());
    }

    @Test void exactNamedPoiAtPoiLevelCanResolveWithoutInventingStreetNumber() throws Exception {
        assertEquals(1, candidates(resolve("北京南站", STATION_ADDRESS, "{}",
                geo("北京市丰台区永外大街北京南站", "兴趣点", "北京市", "丰台区", "116.378,39.865"), new ArrayList<>())).size());
    }

    @Test void missingGeocoderIdentityIsRejectedEvenWithValidCoordinates() throws Exception {
        assertTrue(candidates(resolve("北京南站", STATION_ADDRESS, "{}",
                "{\"geocodes\":[{\"city\":\"北京市\",\"location\":\"116.378,39.865\"}]}", new ArrayList<>())).isEmpty());
    }

    @Test void wrongCityIsStillRejectedForSourceAddressMatch() throws Exception {
        assertTrue(candidates(resolve("北京南站", STATION_ADDRESS, "{}",
                geo(STATION_ADDRESS, "门址", "上海市", "丰台区", "116.378,39.865"), new ArrayList<>())).isEmpty());
    }

    @Test void missingWebProvenanceCannotEnableBrandGeocoding() throws Exception {
        String raw = "{\"provider\":\"deepseek_search\",\"pois\":[{\"name\":\"星巴克\",\"address\":\"三里屯路19号\",\"city\":\"北京市\"}]}";
        var calls = new ArrayList<String>();
        var result = JSON.readTree(facade(raw, geo(BRAND_ADDRESS, "门址", "北京市", "朝阳区", "116.454,39.934"), calls)
                .resolve(request("星巴克", "{\"brand\":\"星巴克\"}")));
        assertTrue(candidates(result).isEmpty());
        assertFalse(calls.contains("maps_geo"));
    }

    @Test void referenceAnchorCannotUseAdjacentBusStop() throws Exception {
        var result = JSON.readTree(facade(source("北京南站", STATION_ADDRESS),
                geo("北京市丰台区北京南站(公交站)", "公交地铁站点", "北京市", "丰台区", "116.378,39.865"), new ArrayList<>())
                .resolve("{\"destinations\":[\"博物馆\"],\"reference\":\"北京南站\",\"city\":\"北京\"}"));
        assertTrue(result.path("message").asText().contains("参考地点"));
    }

    @Test void nearbyRailStationCannotUseAdjacentBusStop() throws Exception {
        var result = JSON.readTree(facade(source("北京南站", STATION_ADDRESS),
                geo("北京市丰台区北京南站(公交站)", "公交地铁站点", "北京市", "丰台区", "116.378,39.865"), new ArrayList<>())
                .resolve("{\"destinations\":[\"火车站\"],\"location\":\"116.378,39.865\"}"));
        assertTrue(candidates(result).isEmpty());
    }

    @Test void validatedWebPointStillCannotEscapeOriginalNearbyRadius() throws Exception {
        var result = JSON.readTree(facade(source("北京南站", STATION_ADDRESS),
                geo(STATION_ADDRESS, "门址", "北京市", "丰台区", "116.378,39.865"), new ArrayList<>())
                .resolve("{\"destinations\":[\"火车站\"],\"location\":\"121.475,31.228\"}"));
        assertTrue(candidates(result).isEmpty());
    }

    private static JsonNode resolve(String name, String address, String constraint, String geocode, List<String> calls) throws Exception {
        return JSON.readTree(facade(source(name, address), geocode, calls).resolve(request(name, constraint)));
    }

    private static String source(String name, String address) throws Exception {
        return JSON.writeValueAsString(Map.of("provider", "deepseek_search", "pois", List.of(Map.of(
                "name", name, "address", address, "city", "北京市", "sourceProvider", "deepseek_search",
                "sourceUrl", "https://example.org/public-places", "evidenceQuote", name + " 地址：" + address,
                "evidenceField", "content", "retrievedAt", RETRIEVED))));
    }

    private static String request(String name, String constraint) throws Exception {
        return JSON.writeValueAsString(Map.of("destinations", List.of(name), "city", "北京", "constraints", List.of(JSON.readTree(constraint))));
    }

    private static JsonNode candidates(JsonNode result) { return result.path("destinations").path(0).path("candidates"); }

    private static String geo(String address, String level, String city, String district, String location) throws Exception {
        return JSON.writeValueAsString(Map.of("geocodes", List.of(Map.of("formatted_address", address,
                "level", level, "city", city, "district", district, "location", location))));
    }

    private static NavigationToolFacade facade(String raw, String geocode, List<String> calls) {
        Map<String, FunctionTool> tools = new LinkedHashMap<>();
        String schema = "{\"type\":\"object\",\"properties\":{\"keywords\":{\"type\":\"string\"},\"city\":{\"type\":\"string\"},\"address\":{\"type\":\"string\"}}}";
        for (String name : List.of("maps_text_search", "maps_around_search", "maps_regeocode", "maps_geo")) tools.put(name, new FunctionTool(name, name, schema));
        return new NavigationToolFacade(tools, (name, args) -> {
            calls.add(name);
            return switch (name) {
                case "maps_geo" -> geocode;
                case "maps_regeocode" -> "{\"city\":\"北京市\"}";
                default -> raw;
            };
        }, false);
    }
}
