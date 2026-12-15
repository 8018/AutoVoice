package com.autovoice.server.navigation;

import java.util.List;

/** A preview is not an instruction. The source owns the path IDs and their lifetime. */
@FunctionalInterface
public interface RoutePlanner {
    PlanResult preview(PlanQuery request);

    record Point(double lat, double lon, String crs) {}
    record PlanQuery(String operationId, Point origin, List<Point> orderedStops, NavigationQuery.Routing preference) {
        public PlanQuery {
            orderedStops = List.copyOf(orderedStops);
            if (orderedStops.isEmpty() || orderedStops.size() > 5) throw new IllegalArgumentException("invalid trip");
        }
    }
    record Path(String id, Long distanceMeters, Long durationSeconds, Double tollYuan) {}
    record PlanResult(String status, String source, String planId, Long expiresAtMs,
                      boolean executable, List<Path> paths) {
        public PlanResult { paths = List.copyOf(paths); }
    }
}
