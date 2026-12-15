package com.autovoice.server.navigation;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The implementation owns source-specific ranking, field conversion and rate limits. */
@FunctionalInterface
public interface PlaceResolver {
    Result search(NavigationQuery.StopQuery query);

    /** Retained in the trusted result. Only the opaque place reference travels to the device. */
    record Evidence(String source, String field, String value, Instant retrievedAt, Map<String, String> details) {
        public Evidence {
            if (source.isBlank() || field.isBlank() || value.isBlank() || retrievedAt == null)
                throw new IllegalArgumentException("invalid source evidence");
            details = Map.copyOf(details);
        }
    }

    record Place(String name, double lat, double lon, String crs, String evidenceRef, List<Evidence> evidence) {
        public Place(String name, double lat, double lon, String crs, String evidenceRef) {
            this(name, lat, lon, crs, evidenceRef, List.of());
        }
        public Place {
            evidence = List.copyOf(evidence);
            if (name == null || name.isBlank() || name.length() > 256 || !Double.isFinite(lat)
                    || !Double.isFinite(lon) || Math.abs(lat) > 90 || Math.abs(lon) > 180
                    || !Set.of("GCJ02", "WGS84").contains(crs)
                    || evidenceRef == null || evidenceRef.isBlank()) throw new IllegalArgumentException("invalid place");
        }
    }

    /** Empty with no saved reference is an unresolved stop, never a reason to drop it. */
    record Result(List<Place> places, String savedRef) {
        public Result {
            places = List.copyOf(places);
            if (places.size() > 3 || (savedRef != null &&
                    (!places.isEmpty() || !Set.of("home", "work").contains(savedRef))))
                throw new IllegalArgumentException("invalid stop result");
        }
    }
}
