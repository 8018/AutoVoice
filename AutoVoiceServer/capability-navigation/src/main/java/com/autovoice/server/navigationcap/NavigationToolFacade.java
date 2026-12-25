package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.FunctionTool;
import com.autovoice.server.contracts.NavigationRoutePreview.Preference;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.ToolCallTrace;
import com.autovoice.server.contracts.ToolCapability;
import com.autovoice.server.contracts.ToolExecutionTraits;
import com.autovoice.server.contracts.ToolFailure;
import com.autovoice.server.navigation.NavigationCity;
import com.autovoice.server.navigation.NavigationQueries;
import com.autovoice.server.navigation.NavigationQuery;
import com.autovoice.server.navigation.PlaceResolver;
import com.autovoice.server.navigationcap.NavigationPlaceConstraintService.Constraints;
import com.autovoice.server.navigationcap.NavigationPoiGateway.PoiRateGate;
import com.autovoice.server.navigationcap.NavigationPoiParsingSupport.Candidate;
import com.autovoice.server.navigationcap.NavigationPoiParsingSupport.CandidateKey;
import com.autovoice.server.navigationcap.NavigationPoiParsingSupport.Place;
import com.autovoice.server.navigationcap.NavigationPoiParsingSupport.SourceEvidence;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.acceptsSourceGeocode;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.airportAccessory;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.airportKey;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.arguments;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.candidateKeys;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.candidates;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.fromGeocode;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.mergeAirportCandidates;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.mergePlaces;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.parseLocation;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.places;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.rankAirports;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.validCoordinates;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.withinRadius;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.BROAD_AIRPORT_QUERY;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.GENERIC_RAIL_STATION;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.STREET_ADDRESS;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.compact;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.isRootAirport;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.shouldSearchAround;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.transportHub;

/** One model call resolving one or more spoken destinations to navigation-ready coordinates. */
final class NavigationToolFacade {
    static final String NAME = "resolve_navigation";
    private static final Logger LOG = LoggerFactory.getLogger(NavigationToolFacade.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final Set<String> SOURCE_TOOLS = Set.of(
            "maps_text_search", "maps_around_search", "maps_regeocode", "maps_geo", "maps_search_detail");

    static final FunctionTool TOOL = new FunctionTool(NAME,
            "解析地点和明确的搜索范围；每站展示最多三个候选。多地点必须按原顺序完整传入，家和公司分别使用“家”和“公司”。保留所有明确条件。不要把未知营业或空闲状态说成已验证。",
            """
            {"type":"object","properties":{
             "destinations":{"type":"array","description":"保留完整地点专名和分馆，如北京南站、上海博物馆(东馆)、上海虹桥机场；不能因 city 已填写而删去名称内的城市。去某明确地点买咖啡、吃饭、接人等只保留该地点，不新增门店或活动为一站。上海的博物馆才是类别检索。","items":{"type":"string"},"minItems":1,"maxItems":5},
             "location":{"type":"string","description":"车辆坐标 lon,lat；有定位时必填"},
             "city":{"type":"string","description":"只填写用户明确说出的城市，包括连在机场等地点名称前的城市。不要把车辆定位或最后已知参考城市填为明确城市；参考城市由服务端独立绑定。"},
             "district":{"type":"string","description":"用户明确指定的区县"},
             "reference":{"type":"string","description":"用户要求在其周边检索的参考地点，destinations 只放要找的类别"},
             "entrance":{"type":"string","description":"用户明确要求的入口或航站楼，例如 T2 或东门"},
             "constraints":{"type":"array","minItems":1,"maxItems":5,
               "description":"逐站对应 destinations，没有条件的站用空对象。这里只放明确的地点筛选条件，不能放到访目的：去广场买咖啡、去车站接人不产生任何条件。具体别名用 alias，地标特征用 feature。",
               "items":{"type":"object","additionalProperties":false,"properties":{
                 "brand":{"type":"string","maxLength":80,"description":"用户明确指定的品牌名"},
                 "category":{"type":"string","maxLength":80,"description":"用户明确要找的地图分类，如找咖啡店用咖啡厅；不能因去某广场喝咖啡而把广场限定为咖啡厅"},
                 "alias":{"type":"string","maxLength":80,"description":"用户说出的具体别名，须与地图登记的别名相符"},
                 "feature":{"type":"string","maxLength":80,"description":"用户明确要求地点具备的待查证特征，如有摩天轮、适合带孩子、快充、桩空闲；买咖啡、接人、送人等到访目的不属于特征"},
                 "openNow":{"type":"boolean","description":"用户明确要求当前营业时填 true"}}}},
             "chargingPlan":{"type":"object","additionalProperties":false,
               "description":"要求顺路且适配、到达保留电量或组合充电与休息时必填。单纯查附近充电站不用填。",
               "properties":{"mode":{"type":"string","enum":["along_route_compatible","arrival_soc","charge_and_rest"]},
                 "minimumArrivalSoc":{"type":"number","minimum":0,"maximum":100,"description":"用户明确说的到达时最低剩余电量百分数"},
                 "minimumRestMinutes":{"type":"integer","minimum":1,"description":"用户明确要求的最少休息分钟数，不能自行补值"},
                 "stopOrder":{"type":"string","enum":["charge_then_rest","rest_then_charge","combined"],"description":"组合补能时用户明确要求的充电和休息顺序；combined表示同站同时安排，不得自行推断"}},
               "required":["mode"]},
             "routePreviewPreference":{"type":"string","enum":["DEFAULT","AVOID_CONGESTION","PREFER_HIGHWAYS","AVOID_HIGHWAYS","LESS_TOLLS","FASTEST"],
               "description":"仅在单目的地只读查路线、时间、距离、比较或明确路线偏好时必填，无明确偏好填 DEFAULT；地点选择后显示路线预览"},
             "limit":{"type":"integer","minimum":1,"maximum":3}},
             "required":["destinations"]}
            """, ToolExecutionTraits.INDEPENDENT_QUERY);

    private final Map<String, FunctionTool> tools;
    private final ToolCapability.Source caller;
    private final NavigationSearchPolicy policy;
    private final boolean coordinateSearchFallbacks;
    private final LongSupplier nanoTime;
    private final Sleeper sleeper;
    private final PoiRateGate poiRateGate;
    private final NavigationTrace trace;
    private final StageGate stages;
    private final NavigationPoiGateway poiGateway;
    private ChargingInputProvider chargingInputs = ChargingInputProvider.UNAVAILABLE;
    private AttributeInputProvider attributeInputs = AttributeInputProvider.UNAVAILABLE;
    private HubAccessPoints accessPoints;
    private int stopIndex = -1; // Only invocation-local forks mutate this index.

    void setHubAccessPoints(HubAccessPoints value) { accessPoints = value; }

    NavigationToolFacade(Map<String, FunctionTool> tools, BiFunction<String, String, String> caller) {
        this(tools, caller, System::nanoTime, Thread::sleep);
    }

    NavigationToolFacade(Map<String, FunctionTool> tools, BiFunction<String, String, String> caller,
                         ChargingInputProvider chargingInputs) {
        this(tools, caller);
        this.chargingInputs = Objects.requireNonNull(chargingInputs);
    }

    NavigationToolFacade(Map<String, FunctionTool> tools, BiFunction<String, String, String> caller,
                         AttributeInputProvider attributeInputs) {
        this(tools, caller);
        this.attributeInputs = Objects.requireNonNull(attributeInputs);
    }

    NavigationToolFacade(Map<String, FunctionTool> tools, BiFunction<String, String, String> caller,
                         boolean coordinateSearchFallbacks) {
        this(tools, caller, coordinateSearchFallbacks, NavigationSearchPolicy.DEFAULT);
    }

    NavigationToolFacade(Map<String, FunctionTool> tools, BiFunction<String, String, String> caller,
                         boolean coordinateSearchFallbacks, NavigationSearchPolicy policy) {
        this(tools, (name, args, gate) -> caller.apply(name, args), coordinateSearchFallbacks, policy);
    }

    NavigationToolFacade(Map<String, FunctionTool> tools, ToolCapability.Source caller,
                         boolean coordinateSearchFallbacks, NavigationSearchPolicy policy) {
        this(tools, caller, System::nanoTime, Thread::sleep, new PoiRateGate(), NavigationTrace.NONE,
                coordinateSearchFallbacks, policy);
    }

    NavigationToolFacade(Map<String, FunctionTool> tools, BiFunction<String, String, String> caller,
                         LongSupplier nanoTime, Sleeper sleeper) {
        this(tools, (name, args, gate) -> caller.apply(name, args), nanoTime, sleeper,
                new PoiRateGate(), NavigationTrace.NONE, true, NavigationSearchPolicy.DEFAULT);
    }

    private NavigationToolFacade(Map<String, FunctionTool> tools, ToolCapability.Source caller,
                                 LongSupplier nanoTime, Sleeper sleeper, PoiRateGate gate, ToolCallTrace trace,
                                 boolean coordinateSearchFallbacks, NavigationSearchPolicy policy) {
        this.policy = policy;
        this.tools = tools;
        this.caller = caller;
        this.coordinateSearchFallbacks = coordinateSearchFallbacks;
        this.nanoTime = nanoTime;
        this.sleeper = sleeper;
        this.poiRateGate = gate;
        this.trace = NavigationTrace.from(trace.diagnostics());
        this.stages = trace.stages();
        this.poiGateway = new NavigationPoiGateway(tools, caller, policy, nanoTime, sleeper, gate, this.trace, this.stages);
    }

    String resolve(String argumentsJson) { return resolve(argumentsJson, NavigationTrace.NONE); }

    /** Proposal mode never asks a POI supplier to interpret route constraints or user consent. */
    NavigationQueries.Resolution query(String utterance, String arguments, ToolCallTrace trace) {
        try {
            var args = JSON.readTree(arguments);
            var destinations = args.path("destinations");
            var filters = args.path("constraints");
            if (!(args instanceof ObjectNode source) || !destinations.isArray() || args.has("chargingPlan")
                    || (!filters.isMissingNode()
                        && (!filters.isArray() || (!filters.isEmpty() && filters.size() != destinations.size())))) {
                throw new IllegalArgumentException("请确认有序地点和对应条件。");
            }
            var stops = new ArrayList<NavigationQuery.StopQuery>();
            String spoken = utterance == null ? "" : utterance.replaceAll("\\s+", "");
            String city = args.path("city").asText("").strip().replaceFirst("市$", "");
            for (int i = 0; i < destinations.size(); i++) {
                var name = destinations.get(i);
                if (!name.isTextual()) throw new IllegalArgumentException("请提供有效地点。");
                var filter = filters.path(i);
                if (!filter.isMissingNode() && !filter.isObject()) throw new IllegalArgumentException("无效地点条件。");
                String place = name.textValue().strip();
                // Restore a city the model split off a spoken proper name before validating
                // route order (e.g. destination-first “导航去深圳北站，途经东湖公园”).
                if (destinations.size() > 1 && !city.isBlank() && !place.isBlank()
                        && spoken.indexOf(place) == spoken.lastIndexOf(place)
                        && NavigationQueries.savedRef(place) == null) {
                    for (String prefix : List.of(city, city + "市", city + "的", city + "市的")) {
                        if (spoken.contains(prefix + place) && NavigationCity.PREFIX.matcher(prefix + place).matches()) {
                            place = prefix + place;
                            break;
                        }
                    }
                }
                stops.add(new NavigationQuery.StopQuery(place, filter.isEmpty() ? "" : filter.toString()));
            }
            var query = NavigationQuery.interpret(utterance, stops, args.path("routePreviewPreference").asText(null));
            var results = queryPlaces(source, query, trace);
            return new NavigationQueries(results::get).resolve(query);
        } catch (java.io.IOException error) {
            throw new IllegalArgumentException("invalid navigation arguments", error);
        }
    }

    /** Keep one city lookup and one source trace even when a trip contains repeated stops. */
    private Map<NavigationQuery.StopQuery, PlaceResolver.Result> queryPlaces(
            ObjectNode source, NavigationQuery query, ToolCallTrace trace) throws java.io.IOException {
        var batch = source.deepCopy();
        batch.remove(List.of("routePreviewPreference", "constraints"));
        var names = batch.putArray("destinations");
        var filters = JSON.createArrayNode();
        var keys = query.stops().stream().distinct().filter(stop -> {
            if (NavigationQueries.savedRef(stop.name()) == null) return true;
            if (!stop.filterKey().isEmpty()) throw new IllegalArgumentException("无法核验常用地址附加条件。");
            return false;
        }).toList();
        if (keys.isEmpty()) return Map.of();
        for (var stop : keys) {
            names.add(stop.name());
            filters.add(stop.filterKey().isEmpty() ? JSON.createObjectNode() : JSON.readTree(stop.filterKey()));
        }
        if (keys.stream().anyMatch(stop -> !stop.filterKey().isEmpty())) batch.set("constraints", filters);
        var output = JSON.readTree(resolve(batch.toString(), trace, query.stops().size() > 1));
        if (output.path("blocked").asBoolean()) throw new IllegalArgumentException(output.path("message").asText());
        var resolved = output.path("destinations");
        if (!resolved.isArray() || resolved.size() != keys.size()) {
            throw new IllegalArgumentException("请确认完整的有序地点。");
        }
        var results = new LinkedHashMap<NavigationQuery.StopQuery, PlaceResolver.Result>();
        for (int i = 0; i < keys.size(); i++) {
            var places = new ArrayList<PlaceResolver.Place>();
            for (var poi : resolved.get(i).path("candidates")) {
                if (!poi.path("lat").isNumber() || !poi.path("lon").isNumber()) continue;
                var evidence = new ArrayList<PlaceResolver.Evidence>();
                for (var item : poi.path("conditionEvidence")) {
                    var details = new LinkedHashMap<String, String>();
                    item.fields().forEachRemaining(entry -> details.put(entry.getKey(), entry.getValue().asText()));
                    evidence.add(new PlaceResolver.Evidence(item.path("source").asText(), item.path("field").asText(),
                            item.path("value").asText(), Instant.parse(item.path("retrievedAt").asText()), details));
                }
                places.add(new PlaceResolver.Place(poi.path("poiname").textValue(), poi.get("lat").doubleValue(),
                        poi.get("lon").doubleValue(), "GCJ02", UUID.randomUUID().toString(), evidence));
                if (places.size() == 3) break;
            }
            results.put(keys.get(i), new PlaceResolver.Result(places, null));
        }
        return results;
    }

    String resolve(String argumentsJson, ToolCallTrace trace) {
        return resolve(argumentsJson, trace, false);
    }

    private String resolve(String argumentsJson, ToolCallTrace call, boolean multiStopRequest) {
        var trace = NavigationTrace.from(call.diagnostics());
        var invocation = new NavigationToolFacade(tools, caller, nanoTime, sleeper, poiRateGate, call,
                coordinateSearchFallbacks, policy);
        invocation.accessPoints = accessPoints;
        invocation.chargingInputs = chargingInputs;
        invocation.attributeInputs = attributeInputs;
        long started = System.nanoTime();
        trace.arguments("bound", argumentsJson);
        String outcome = "map_error";
        try {
            String result = invocation.resolveInternal(argumentsJson, multiStopRequest);
            JsonNode data = JSON.readTree(result);
            outcome = data.path("blocked").asBoolean()
                    ? (NavigationPlaceConstraintService.UNVERIFIED.equals(data.path("message").asText())
                        ? "conditions_unverified" : "capability_unverified")
                    : data.has("message") ? "clarification" : "resolved";
            return result;
        } catch (java.io.IOException error) {
            throw new ToolFailure("invalid resolution result", error);
        } finally {
            trace.finish(outcome, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }
    }

    private String resolveInternal(String argumentsJson, boolean multiStopRequest) {
        try {
            JsonNode args = JSON.readTree(argumentsJson);
            if (args.has("chargingPlan")) return ChargingTripPlanner.resolve(args, chargingInputs);
            JsonNode destinations = args.path("destinations");
            if (!destinations.isArray() || destinations.isEmpty()) {
                throw new IllegalArgumentException("destinations must contain place names");
            }
            if (destinations.size() > 5) {
                return JSON.createObjectNode().put("message", "一次最多安排5个地点，请减少地点后重试。").toString();
            }
            for (JsonNode destination : destinations) {
                if (!destination.isTextual() || destination.asText().isBlank()
                        || destination.asText().length() > 256) {
                    throw new IllegalArgumentException("each destination must be a valid place name");
                }
            }
            JsonNode requestedConstraints = args.path("constraints");
            List<Constraints> constraints = new ArrayList<>();
            try {
                if (!requestedConstraints.isMissingNode() && (!requestedConstraints.isArray()
                        || requestedConstraints.size() != destinations.size())) {
                    return blocked("请分别说明每个地点需要满足的条件。");
                }
                for (int i = 0; i < destinations.size(); i++) {
                    constraints.add(Constraints.parse(requestedConstraints.path(i)));
                }
            } catch (IllegalArgumentException e) {
                return blocked(e.getMessage());
            }
            List<String> unsupported = constraints.stream().flatMap(value -> value.unsupported().stream())
                    .distinct().toList();
            if (!unsupported.isEmpty()) {
                String verified = NavigationAttributePlanner.resolve(args, constraints, attributeInputs);
                if (verified != null) return verified;
                return JSON.createObjectNode().put("blocked", true)
                        .put("message", "地图无法核验“" + String.join("、", unsupported)
                                + "”。请补充地点名称，或说明可以放宽哪些条件。")
                        .set("unknownConditions", JSON.valueToTree(unsupported)).toString();
            }
            Preference previewPreference = null;
            if (args.has("routePreviewPreference")) {
                try {
                    previewPreference = Preference.valueOf(args.path("routePreviewPreference").asText());
                } catch (IllegalArgumentException e) {
                    return blocked("请说要比较的路线偏好。");
                }
                if (destinations.size() != 1) {
                    return blocked("请先选择一个目的地预览路线。");
                }
            }
            String location = args.path("location").asText("");
            if (parseLocation(location) == null) location = "";
            int limit = Math.max(1, Math.min(3, args.path("limit").asInt(3)));
            boolean multiStop = multiStopRequest || destinations.size() > 1;
            if (multiStop) limit = 3;
            Set<CandidateKey> excluded = candidateKeys(args.path("excluded"));
            ObjectNode out = JSON.createObjectNode();
            if (previewPreference != null) out.put("routePreviewPreference", previewPreference.name());
            ArrayNode resolved = out.putArray("destinations");
            String currentCity = args.path("locationReferenceCity").asText("").strip();
            boolean cityLookupAttempted = false;
            // When a model repeats a station's city in the global city field, the other
            // stops can still use the device's city. Preserve the shared scope without a fix.
            String scope = args.path("city").asText("").strip();
            boolean scopedStop = multiStop && !scope.isBlank() && (!currentCity.isBlank() || !location.isBlank())
                    && StreamSupport.stream(destinations.spliterator(), false)
                        .anyMatch(stop -> NavigationSearchCriteria.namesCity(stop.asText(), scope));
            for (int i = 0; i < destinations.size(); i++) {
                stopIndex = i;
                JsonNode destination = destinations.get(i);
                Constraints conditions = constraints.get(i);
                String savedPlace = multiStop ? savedPlace(destination.asText()) : "";
                if (!savedPlace.isBlank() && conditions.active()) {
                    return blocked(NavigationPlaceConstraintService.UNVERIFIED);
                }
                if (!savedPlace.isBlank()) {
                    resolved.addObject().put("query", destination.asText().strip()).put("savedPlace", savedPlace);
                    trace.stop(stopIndex, "saved_place", List.of());
                    continue;
                }
                NavigationSearchCriteria search = NavigationSearchCriteria.parse(
                        destination.asText(), args, conditions, multiStop, scopedStop);
                if (search.city().isBlank()) {
                    if (currentCity.isBlank() && !location.isBlank() && !cityLookupAttempted) {
                        cityLookupAttempted = true;
                        currentCity = poiGateway.reverseGeocodeCity(stopIndex, location);
                    }
                    if (!currentCity.isBlank()) {
                        search = new NavigationSearchCriteria(search.query(), currentCity, search.district(),
                                search.reference(), search.entrance(), currentCity, true);
                    }
                }
                LOG.info("navigation_city_scope stop={} hasFix={} cityScope={}", i, !location.isBlank(),
                        search.city().isBlank() ? "unknown" : search.inferredCity() ? "device" : "specified");
                ObjectNode item = resolved.addObject().put("query", search.query());
                ArrayNode matches;
                if (search.city().isBlank()) {
                    matches = JSON.createArrayNode();
                    out.put("message", "请说要查找的城市。");
                } else if (!search.reference().isBlank()) {
                    String center = poiGateway.referenceCenter(stopIndex, search);
                    if (center.isBlank()) {
                        matches = JSON.createArrayNode();
                        out.put("message", "请说更具体的参考地点名称或地址。");
                    } else {
                        matches = resolveOne(search, center, limit, excluded, conditions);
                    }
                } else {
                    matches = resolveOne(search, location, limit, excluded, conditions);
                }
                if (!multiStop && !conditions.active() && search.entrance().isBlank()
                        && search.reference().isBlank() && !matches.isEmpty() && accessPoints != null
                        && StreamSupport.stream(matches.spliterator(), false)
                                .allMatch(point -> transportHub(point.path("poiname").asText()))) {
                    int hubs = matches.size();
                    matches = accessPoints.expand(search.city(), matches, stages);
                    item.put("hubAccess", true);
                    if (matches.isEmpty() || hubs > 1 && matches.size() == 1) {
                        matches.removeAll();
                        out.put("message", "未查到足够的可靠进出点，请说具体的站名、航站楼、广场或停车场。");
                    }
                }
                item.set("candidates", matches);
                trace.stop(stopIndex,
                        matches.isEmpty() ? conditions.active() ? "conditions_unverified" : "no_candidates" : "resolved",
                        StreamSupport.stream(matches.spliterator(), false)
                                .map(match -> match.path("poiname").asText("")).toList());
                if (!multiStop) {
                    ObjectNode searchState = search.toJson();
                    if (conditions.active()) searchState.set("constraints", requestedConstraints);
                    if (previewPreference != null) searchState.put("routePreviewPreference", previewPreference.name());
                    out.set("search", searchState);
                }
                if (!matches.isEmpty() && search.isChargingStation()) {
                    out.put("availabilityNotice", "充电桩空闲状态未知。");
                }
                if (matches.isEmpty() && conditions.active()) {
                    out.put("blocked", true);
                    if (!out.has("message")) {
                        out.put("message", excluded.isEmpty() ? NavigationPlaceConstraintService.UNVERIFIED
                                : "没有找到更多符合原有条件的候选。");
                    }
                }
                if (matches.isEmpty() && !out.has("message")) {
                    if (!excluded.isEmpty()) out.put("message", "没有找到更多候选。");
                    else if (!search.entrance().isBlank()) out.put("message", "未找到指定入口，请说完整的入口名称。");
                    else if (STREET_ADDRESS.matcher(search.query()).matches()) out.put("message", "未找到这个门牌，请确认完整地址。");
                    else out.put("message", "未找到可靠地点，请说更具体的地点名称。");
                }
            }
            out.put("instruction", out.has("message")
                    ? (multiStop ? "不得打开路线。" : "") + out.path("message").asText()
                    : multiStop
                        ? "保留每站候选及原有顺序，生成行程草稿并等待用户确认"
                        : resolved.path(0).path("candidates").size() == 1 && previewPreference == null
                            && !resolved.at("/0/candidates/0/poiname").asText().matches(".*(?:机场|[东南西北]站|高铁站|铁路站|火车站)$")
                            && !out.has("availabilityNotice") && !out.path("search").has("constraints")
                            ? "使用已核实的唯一目的地导航" : "向用户展示候选，等待下一轮确认");
            return JSON.writeValueAsString(out);
        } catch (StageGate.Revoked | ToolFailure e) {
            throw e;
        } catch (Exception e) {
            StageGate.Revoked.rethrow(e);
            throw new ToolFailure("resolve_navigation failed: " + e.getMessage(), e);
        }
    }

    private static String blocked(String message) {
        return JSON.createObjectNode().put("blocked", true).put("message", message).toString();
    }

    private static String savedPlace(String query) {
        return Objects.toString(NavigationQueries.savedRef(query), "");
    }

    private ArrayNode resolveOne(NavigationSearchCriteria criteria, String location, int limit,
                                 Set<CandidateKey> excluded, Constraints constraints) {
        String query = criteria.query();
        String city = criteria.city();
        boolean referenced = !criteria.reference().isBlank();
        if (city.isBlank() && !referenced && criteria.isGenericLocationQuery()) city = criteria.locationReferenceCity();
        // A trusted reference city scopes fallback search/geocoding, without changing fresh nearby mode.
        boolean cityScoped = (!criteria.inferredCity() && !criteria.city().isBlank()) || !criteria.district().isBlank();
        boolean broadAirportQuery = BROAD_AIRPORT_QUERY.matcher(compact(query)).matches()
                && criteria.entrance().isBlank();
        boolean genericRailStation = GENERIC_RAIL_STATION.matcher(compact(query)).matches();
        if (genericRailStation && !cityScoped && !referenced && !constraints.active()) {
            return toJson(poiGateway.resolveRailStationCandidates(stopIndex, location, city, excluded),
                    limit, excluded, Constraints.NONE);
        }
        int recallLimit = policy.recallLimit();
        boolean nearby = referenced || !cityScoped && shouldSearchAround(query);
        String searchName = nearby && !location.isBlank() && tools.containsKey("maps_around_search")
                ? "maps_around_search" : "maps_text_search";
        if (referenced && !"maps_around_search".equals(searchName)) {
            return JSON.createArrayNode();
        }
        FunctionTool search = tools.get(searchName);
        if (search == null) search = tools.get("maps_text_search");
        if (search == null) throw new ToolFailure("AMap search tool is unavailable");

        Map<String, Object> values = new LinkedHashMap<>();
        String keywords = constraints.keywords(criteria.keywords());
        values.put("keywords", keywords);
        values.put("keyword", keywords);
        values.put("query", keywords);
        values.put("location", cityScoped && !referenced ? "" : location);
        values.put("center", cityScoped && !referenced ? "" : location);
        values.put("city", city);
        values.put("citylimit", !city.isBlank());
        values.put("offset", recallLimit);
        int radius = referenced ? policy.referenceRadiusMeters() : policy.vehicleRadiusMeters();
        double[] center = nearby ? parseLocation(location) : null;
        values.put("radius", radius);
        values.put("sortrule", "distance");
        values.put("limit", recallLimit);
        values.put("page_size", recallLimit);
        values.put("pageSize", recallLimit);
        String raw;
        try {
            raw = poiGateway.queryCall(stopIndex, search.name(), arguments(search, values));
        } catch (ToolFailure primaryError) {
            if (!coordinateSearchFallbacks || referenced || !"maps_around_search".equals(search.name())
                    || !tools.containsKey("maps_text_search")) {
                throw primaryError;
            }
            LOG.warn("AMap around search failed; falling back to text search: {}",
                    primaryError.getMessage());
            search = tools.get("maps_text_search");
            raw = poiGateway.queryCall(stopIndex, search.name(), arguments(search, values));
        }
        List<Candidate> direct = poiGateway.scopedCandidates(stopIndex, raw, recallLimit, search, city);
        List<Place> places = places(raw, recallLimit);

        // 周边搜索适合“附近咖啡店”这类相对目的地，但某些返回只含名称/地址而没有坐标。
        // 先用文本搜索补一次可直接导航的坐标，避免为每个候选消耗 maps_geo 配额。
        if (coordinateSearchFallbacks && direct.isEmpty() && !referenced
                && "maps_around_search".equals(search.name())
                && tools.containsKey("maps_text_search")) {
            FunctionTool textSearch = tools.get("maps_text_search");
            try {
                Map<String, Object> textValues = new LinkedHashMap<>(values);
                String textRaw = poiGateway.queryCall(stopIndex, textSearch.name(), arguments(textSearch, textValues));
                List<Candidate> textCandidates = poiGateway.scopedCandidates(stopIndex, textRaw, recallLimit, textSearch, city);
                direct = textCandidates;
                places = mergePlaces(places(textRaw, recallLimit), places, recallLimit);
            } catch (ToolFailure error) {
                LOG.warn("AMap coordinate enrichment through text search failed; keeping around results: {}",
                        error.getMessage());
            }
        }

        if (broadAirportQuery && !cityScoped && !referenced
                && !location.isBlank() && tools.containsKey("maps_text_search")) {
            String resolvedCity = city.isBlank() ? poiGateway.reverseGeocodeCity(stopIndex, location) : city;
            if (!resolvedCity.isBlank()) {
                city = resolvedCity;
                FunctionTool textSearch = tools.get("maps_text_search");
                Map<String, Object> textValues = new LinkedHashMap<>(values);
                textValues.put("city", resolvedCity);
                textValues.put("citylimit", true);
                try {
                    String textRaw = poiGateway.queryCall(stopIndex, textSearch.name(), arguments(textSearch, textValues));
                    direct = mergeAirportCandidates(direct,
                            poiGateway.scopedCandidates(stopIndex, textRaw, recallLimit, textSearch, city));
                    places = mergePlaces(places(textRaw, recallLimit), places, recallLimit);
                } catch (ToolFailure error) {
                    LOG.warn("AMap citywide airport enrichment failed; keeping nearby results: {}",
                            error.getMessage());
                }
            }
        }
        direct = direct.stream().filter(candidate -> {
            String reason = !validCoordinates(candidate) ? "invalid_coordinates"
                    : constraints.rejectionReason(candidate.name(), candidate.category(), candidate.alias());
            if (reason.isEmpty() && candidate.name().isBlank()) reason = "missing_name";
            if (reason.isEmpty() && !criteria.matches(candidate.name(), candidate.address(),
                    candidate.city(), candidate.district(), candidate.alias())) {
                reason = "place_identity_mismatch";
            }
            if (reason.isEmpty() && !(broadAirportQuery && !referenced || withinRadius(center, candidate, radius))) {
                reason = "outside_radius";
            }
            trace.candidate(stopIndex, "direct", candidate.name(), reason.isEmpty() ? "passed_filter" : reason);
            return reason.isEmpty();
        }).toList();
        if (tools.containsKey("maps_search_detail") && (constraints.active() || !criteria.entrance().isBlank()
                || criteria.isNamedAirport() || criteria.isExactPlace() || criteria.isChargingStation())) {
            long resolvedCount = direct.stream().map(CandidateKey::from)
                    .filter(key -> !excluded.contains(key)).distinct().limit(limit).count();
            int remaining = limit - (int) resolvedCount;
            if (remaining > 0) {
                List<Candidate> enriched = poiGateway.verifiedDetails(stopIndex, places, constraints, criteria,
                        center, radius, remaining, excluded, direct);
                if (!enriched.isEmpty()) {
                    direct = new ArrayList<>(direct);
                    direct.addAll(enriched);
                }
            }
        }
        boolean webBrandGeocoding = constraints.brandOnly()
                && places.stream().anyMatch(Place::hasWebEvidence);
        if (constraints.active() && !webBrandGeocoding) {
            return toJson(broadAirportQuery ? rankAirports(direct, location) : direct, limit, excluded, constraints);
        }
        places = places.stream().filter(place -> {
            boolean match = criteria.matches(place.name(), place.address(), place.city(), place.district())
                    && (!constraints.active() || place.hasWebEvidence() && constraints.matchesBrand(place.name()));
            if (!match) trace.candidate(stopIndex, "place", place.name(), "place_identity_mismatch");
            return match;
        }).toList();
        if (!direct.isEmpty() && !broadAirportQuery) {
            return toJson(direct, limit, excluded, constraints);
        }

        if (broadAirportQuery && !direct.isEmpty()) {
            direct = mergeAirportCandidates(direct, List.of());
            Set<String> resolvedAirports = direct.stream()
                    .filter(candidate -> isRootAirport(candidate.name()))
                    .map(candidate -> airportKey(candidate.name()))
                    .collect(Collectors.toSet());
            places = places.stream()
                    .filter(place -> !resolvedAirports.contains(airportKey(place.name())))
                    .toList();
            if (places.isEmpty()) return toJson(rankAirports(direct, location), limit, excluded, constraints);
        }

        if (places.isEmpty()) {
            if (webBrandGeocoding || !criteria.entrance().isBlank() || nearby || !criteria.district().isBlank()
                    || criteria.isStreetAddress() || criteria.isChargingStation()
                    || criteria.isNamedAirport() || criteria.isExactPlace()) {
                return JSON.createArrayNode();
            }
            places = List.of(new Place(query, query));
        }
        if (broadAirportQuery) {
            places = places.stream()
                    .sorted(Comparator.comparingInt(place -> isRootAirport(place.name()) ? 0 : 1)).toList();
        }
        List<Candidate> geocoded = new ArrayList<>();
        FunctionTool geo = tools.get("maps_geo");
        ToolFailure firstGeoError = null;
        if (geo == null) return toJson(direct, limit, excluded, constraints);
        for (Place place : places) {
            if (broadAirportQuery && airportAccessory(place.name())) continue;
            Map<String, Object> geoValues = new LinkedHashMap<>();
            String placeCity = city.isBlank() ? place.city() : city;
            String address = String.join(" ", placeCity, place.address(), place.name()).trim();
            geoValues.put("address", address);
            geoValues.put("city", placeCity);
            try {
                List<Candidate> points = candidates(
                        poiGateway.callRateLimitedPoiTool(stopIndex, geo, arguments(geo, geoValues)), 1);
                if (!points.isEmpty()) {
                    Candidate point = points.getFirst();
                    if (!poiGateway.cityVerified(stopIndex, point, city, false)
                            || !criteria.acceptsGeocode(point) || !acceptsSourceGeocode(place, point)) {
                        trace.candidate(stopIndex, "geocode", place.name(), "geocode_identity_mismatch");
                        continue;
                    }
                    Candidate candidate = fromGeocode(place, point);
                    String reason = !validCoordinates(candidate) ? "invalid_coordinates"
                            : !(broadAirportQuery && !referenced || withinRadius(center, candidate, radius)) ? "outside_radius"
                            : excluded.contains(CandidateKey.from(candidate)) || geocoded.contains(candidate)
                                ? "excluded_or_duplicate" : "";
                    trace.candidate(stopIndex, "geocode", place.name(), reason.isEmpty() ? "passed_filter" : reason);
                    if (reason.isEmpty()) geocoded.add(candidate);
                } else {
                    trace.candidate(stopIndex, "geocode", place.name(), "missing_coordinates");
                }
            } catch (ToolFailure error) {
                trace.candidate(stopIndex, "geocode", place.name(), "geocode_error");
                if (firstGeoError == null) firstGeoError = error;
                LOG.warn("AMap geocode failed for one candidate; continuing with remaining candidates: {}",
                        error.getMessage());
            }
            if (geocoded.size() >= limit) break;
        }
        if (direct.isEmpty() && geocoded.isEmpty() && firstGeoError != null) throw firstGeoError;
        List<Candidate> result = broadAirportQuery ? mergeAirportCandidates(direct, geocoded) : geocoded;
        return toJson(broadAirportQuery ? rankAirports(result, location) : result, limit, excluded, constraints);
    }

    private ArrayNode toJson(List<Candidate> candidates, int limit, Set<CandidateKey> excluded,
                             Constraints constraints) {
        ArrayNode out = JSON.createArrayNode();
        Set<CandidateKey> seen = new LinkedHashSet<>(excluded);
        for (Candidate candidate : candidates) {
            String reason = out.size() >= limit ? "candidate_limit"
                    : candidate.name().isBlank() ? "missing_name"
                    : !validCoordinates(candidate) ? "invalid_coordinates"
                    : !seen.add(CandidateKey.from(candidate)) ? "excluded_or_duplicate" : "";
            trace.candidate(stopIndex, "final_selection", candidate.name(), reason.isEmpty() ? "selected" : reason);
            if (!reason.isEmpty()) continue;
            ObjectNode item = out.addObject();
            item.put("poiname", candidate.name());
            item.put("lat", candidate.lat());
            item.put("lon", candidate.lon());
            if (!candidate.address().isBlank()) item.put("address", candidate.address());
            if (constraints.active()) {
                if (candidate.source() != null) {
                    SourceEvidence source = candidate.source();
                    constraints.addWebBrandEvidence(item, candidate.name(), source.url(), source.quote(),
                            source.field(), Instant.ofEpochMilli(source.retrievedAt()));
                } else {
                    constraints.addEvidence(item, candidate.name(), candidate.category(), candidate.alias(),
                            candidate.retrievedAt());
                }
            }
        }
        return out;
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }
}
