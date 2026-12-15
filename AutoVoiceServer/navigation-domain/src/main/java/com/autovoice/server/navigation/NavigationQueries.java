package com.autovoice.server.navigation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;

import static com.autovoice.server.navigation.NavigationQuery.StopQuery;

/** All deduplication is local to one request and one bound source snapshot. */
public final class NavigationQueries {
    public record Stop(String id, StopQuery query, PlaceResolver.Result result) {}
    public record Resolution(NavigationQuery query, List<Stop> stops) {
        public Resolution { stops = List.copyOf(stops); }
    }

    private final PlaceResolver places;
    public NavigationQueries(PlaceResolver places) { this.places = Objects.requireNonNull(places); }

    public Resolution resolve(NavigationQuery query) {
        var cache = new HashMap<StopQuery, PlaceResolver.Result>();
        var ordered = new ArrayList<Stop>();
        for (var stop : query.stops()) {
            var result = cache.computeIfAbsent(stop, this::resolveStop);
            ordered.add(new Stop("s" + (ordered.size() + 1), stop, result));
        }
        return new Resolution(query, ordered);
    }

    public Resolution refine(Resolution previous, String stopId, String replacement) {
        var ordered = new ArrayList<>(previous.stops());
        for (int i = 0; i < ordered.size(); i++) {
            if (!ordered.get(i).id().equals(stopId)) continue;
            var query = previous.query().replace(i, replacement);
            var stop = query.stops().get(i);
            ordered.set(i, new Stop(stopId, stop, resolveStop(stop)));
            return new Resolution(query, ordered);
        }
        throw new IllegalArgumentException("unknown stop");
    }

    public static String savedRef(String name) {
        return switch (name.strip()) {
            case "家", "我家", "回家", "家庭地址" -> "home";
            case "公司", "我的公司", "去公司", "上班" -> "work";
            default -> null;
        };
    }

    private PlaceResolver.Result resolveStop(StopQuery query) {
        String saved = savedRef(query.name());
        if (saved == null) return Objects.requireNonNull(places.search(query));
        if (!query.filterKey().isEmpty()) throw new IllegalArgumentException("无法核验常用地址附加条件。");
        return new PlaceResolver.Result(List.of(), saved);
    }
}
