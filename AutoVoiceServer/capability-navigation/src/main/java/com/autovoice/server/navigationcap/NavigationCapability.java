package com.autovoice.server.navigationcap;
import com.autovoice.server.contracts.tools.ToolCallTrace;
import com.autovoice.server.contracts.tools.FunctionTool;

import com.autovoice.server.businesscatalog.NavigationRoutePreview;
import com.autovoice.server.businesscatalog.context.RequestLocation;
import com.autovoice.server.contracts.tools.FunctionTool.CapabilityDescriptor;
import com.autovoice.server.contracts.tools.FunctionTool.ToolCapability;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure;

import com.autovoice.server.businesscatalog.VehicleAgentTools;
import com.autovoice.server.contracts.*;
import com.autovoice.server.navigation.NavigationQueries;
import com.autovoice.server.navigation.RoutePlanner;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

/** Provider-specific routing lives here. No registry or transport implementation is required. */
public final class NavigationCapability implements ToolCapability {
    public static final String ROUTE_PREVIEW = "navigation.route-preview";
    @FunctionalInterface
    public interface PlaceSearch {
        String search(StageGate gate, String name, String arguments, BiFunction<String,String,String> maps);
    }

    private final PlaceSearch search;
    private final NavigationSearchPolicy policy;
    private final Function<String,AmapRoutePreview> planner;

    public NavigationCapability(PlaceSearch search, NavigationSearchPolicy policy) {
        this(search, policy, AmapRoutePreview::from);
    }

    NavigationCapability(PlaceSearch search, NavigationSearchPolicy policy, Function<String,AmapRoutePreview> planner) {
        this.search = search;
        this.policy = policy;
        this.planner = planner;
    }

    private static final CapabilityDescriptor DESCRIPTOR = new CapabilityDescriptor(
            "navigation", "导航解析", "1", "llm", NavigationToolFacade.NAME, List.of("maps_geo"),
            List.of("maps_text_search","maps_around_search"), List.of("maps_search_detail","maps_regeocode"),
            true, List.of("amap-maps"));

    @Override public CapabilityDescriptor descriptor() { return DESCRIPTOR; }
    @Override public String name() { return DESCRIPTOR.name(); }
    @Override public String toolName() { return DESCRIPTOR.toolName(); }

    @Override public boolean accepts(String id, String scope, List<String> declarations) {
        return DESCRIPTOR.accepts(id,scope,declarations);
    }

    @Override public Bound bind(String endpoint, Map<String,FunctionTool> tools, Source source) {
        AmapRoutePreview map = planner.apply(endpoint);
        if (!DESCRIPTOR.missingTools(tools.keySet()).isEmpty()) return new Bound(null, map);
        Source maps = (name, args, gate) -> {
            if (!NavigationToolFacade.SOURCE_TOOLS.contains(name) || !tools.containsKey(name))
                throw new ToolFailure("Navigation source unavailable");
            return source.call(name, args, gate);
        };
        var facade = new NavigationToolFacade(tools, (name, args, gate) -> {
            if (search != null) {
                if ("maps_geo".equals(name) && map != null) return map.geocode(args, gate);
                if ("maps_text_search".equals(name) || "maps_around_search".equals(name))
                    return search.search(gate, name, args, (tool, json) -> maps.call(tool, json, gate));
            }
            return maps.call(name, args, gate);
        }, search == null, policy);
        if (map != null) facade.setHubAccessPoints(map.hubAccessPoints());
        return new Bound(facade, map);
    }

    public static final class Bound implements Binding {
        private final NavigationToolFacade facade;
        private final AmapRoutePreview planner;
        private Bound(NavigationToolFacade facade, AmapRoutePreview planner) {
            this.facade = facade;
            this.planner = planner;
        }
        @Override public Optional<FunctionTool> tool() {
            return facade == null ? Optional.empty() : Optional.of(NavigationToolFacade.TOOL);
        }
        @Override public Set<String> internalTools() { return NavigationToolFacade.SOURCE_TOOLS; }
        @Override public boolean alwaysDirect() { return DESCRIPTOR.alwaysDirect(); }
        @Override public Set<String> suppressedBuiltins() { return Set.of(VehicleAgentTools.NAVIGATE); }
        @Override public String execute(String arguments, ToolCallTrace trace) {
            if (facade == null) throw new ToolFailure("Navigation unavailable");
            return facade.resolve(arguments, trace);
        }
        @Override public Set<String> features() { return available() ? Set.of(ROUTE_PREVIEW) : Set.of(); }
        public boolean available() { return planner != null; }
        public NavigationQueries.Resolution query(String utterance, String arguments, ToolCallTrace trace) {
            if (facade == null) throw new ToolFailure("Navigation unavailable");
            return facade.query(utterance, arguments, trace);
        }

        public RoutePlanner routePlanner(java.time.Duration validity) {
            long ttlMs = validity.toMillis();
            if (ttlMs < 1) throw new IllegalArgumentException("expected positive route validity");
            return request -> {
                var stops = request.orderedStops().stream().map(Bound::coordinate).toList();
                var preference = request.preference() == null ? NavigationRoutePreview.Preference.DEFAULT
                        : NavigationRoutePreview.Preference.valueOf(request.preference().name());
                var result = preview(new NavigationRoutePreview.Request(request.operationId(),
                        coordinate(request.origin()), stops.getLast(), stops.subList(0, stops.size() - 1), preference));
                var paths = result.routes().stream().map(path -> new RoutePlanner.Path(
                        path.id(), path.distanceMeters(), path.durationSeconds(), path.tollYuan())).toList();
                return new RoutePlanner.PlanResult(result.status().name(), result.source(), result.routeSetId(),
                        result.plannedAtMs() == null ? null : Math.addExact(result.plannedAtMs(), ttlMs), false, paths);
            };
        }

        private static NavigationRoutePreview.Coordinate coordinate(RoutePlanner.Point point) {
            return point == null ? null : new NavigationRoutePreview.Coordinate(point.lat(), point.lon(),
                    NavigationRoutePreview.CoordinateSystem.valueOf(point.crs()));
        }

        public NavigationRoutePreview.Result preview(NavigationRoutePreview.Request request) {
            return preview(request, StageGate.OPEN);
        }
        public NavigationRoutePreview.Result preview(NavigationRoutePreview.Request request, StageGate gate) {
            return planner == null
                    ? NavigationRoutePreview.Result.failure(request.operationId(), NavigationRoutePreview.Status.UNAVAILABLE)
                    : planner.preview(request, gate);
        }
        public SessionContext enrichLocation(SessionContext context, long deadlineNanos, StageGate gate) {
            var location = RequestLocation.from(context);
            if (location == null || planner == null) return context;
            String requestId = context.attrs().get("requestId") instanceof String id && id.matches("[A-Za-z0-9_-]{1,96}")
                    ? id : "unavailable";
            return RequestLocation.attach(context, planner.enrichLocation(location, deadlineNanos, requestId, gate));
        }
    }
}
