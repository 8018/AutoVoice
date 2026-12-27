package com.autovoice.server.navigation;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.autovoice.server.navigation.NavigationQuery.*;
import static org.junit.jupiter.api.Assertions.*;

class NavigationQueriesTest {
    @Test void onlyOneUnambiguousRefinementCanReplaceAMissingStop() throws Exception {
        var path = java.nio.file.Path.of("../../shared/fixtures/navigation-refinements.tsv");
        var cases = java.nio.file.Files.readAllLines(path);
        assertFalse(cases.isEmpty());
        for (String row : cases) {
            var parts = row.split("\t", -1);
            assertEquals(2, parts.length, row);
            if (parts[1].equals("<reject>"))
                assertThrows(IllegalArgumentException.class, () -> refinementName(parts[0]), row);
            else assertEquals(parts[1], refinementName(parts[0]), row);
        }
        assertEquals("东湖 路", refinementName("带我去东湖 路"));
        assertEquals("home", NavigationQueries.savedRef(refinementName("导航到我家。")));
    }

    @Test void destinationBeforeWaypointsIsStillTheLastStop() {
        var text = "导航回家，先去超市，再去学校，然后去加油站";
        var route = List.of("超市", "学校", "加油站", "家");
        for (var names : List.of(route, List.of("家", "超市", "学校", "加油站"))) {
            assertEquals(route, normalize(text, names, null).stops().stream().map(StopQuery::name).toList());
        }
        assertThrows(IllegalArgumentException.class, () -> normalize(text, List.of("学校", "超市", "加油站", "家"), null));
        assertThrows(IllegalArgumentException.class, () -> normalize(text, List.of("超市", "学校", "加油站"), null));
        assertThrows(IllegalArgumentException.class, () -> normalize(text, List.of("超市", "加油站", "家"), null));
        assertEquals("机场", normalize("去机场，途经学校", List.of("机场", "学校"), null).stops().getLast().name());
        assertEquals("学校", normalize("去机场，先去学校", List.of("学校", "机场"), null).stops().getFirst().name());
        assertEquals("机场", normalize("先去学校，再去机场", List.of("学校", "机场"), null).stops().getLast().name());
    }

    @Test void purposeAndRouteConstraintsAreIndependentOfHowTheModelEncodedThem() {
        var names = List.of("上海虹桥站", "静安寺", "外滩");
        var text = "先去上海虹桥站，再去静安寺，最后到外滩，别走高速。";
        var request = normalize(text, names, null);
        assertEquals(request, normalize(text, names, "AVOID_HIGHWAYS"));
        assertEquals(Purpose.NAVIGATE, request.purpose());
        assertEquals(Set.of(Routing.AVOID_HIGHWAYS), request.requirements());
        assertTrue(request.preferences().isEmpty());
        assertEquals(Purpose.PREVIEW, normalize("先去公司再回家，只看看不走高速的路线", List.of("公司", "家"), null).purpose());
        assertEquals(Set.of(Routing.AVOID_HIGHWAYS), normalize("导航回家，少走高速", List.of("家"), null).preferences());
        assertEquals(Purpose.SEARCH, normalize("找星巴克", List.of("星巴克"), null).purpose());
        assertEquals(Purpose.SEARCH, normalize("不要导航去第二个", List.of("第二个"), null).purpose());
        assertThrows(IllegalArgumentException.class, () -> normalize("去杭州，优先走高速，不走高速", List.of("杭州"), null));
    }

    @Test void explicitOrderAndHardRequirementsMustSurviveModelOmissions() {
        var text = "先去上海虹桥站，再去静安寺，最后到外滩，不要走高速。";
        var names = List.of("上海虹桥站", "静安寺", "外滩");
        for (var pref : new String[]{null, "AVOID_HIGHWAYS"}) {
            assertEquals(Set.of(Routing.AVOID_HIGHWAYS), normalize(text, names, pref).requirements());
        }
        assertThrows(IllegalArgumentException.class, () -> normalize(text, List.of("上海虹桥站", "外滩", "静安寺"), null));
        assertThrows(IllegalArgumentException.class, () -> normalize(text, List.of("上海虹桥站", "外滩"), null));
        assertEquals(Purpose.NAVIGATE, normalize("请".repeat(10000) + "去外滩", List.of("外滩"), null).purpose());
    }

    @Test void twoSourcesKeepOrderAndOnlyResolveEachIdenticalQueryOnce() {
        for (var source : List.of("one", "two")) {
            var calls = new ArrayList<String>();
            var queries = new NavigationQueries(stop -> {
                calls.add(stop.name());
                return new PlaceResolver.Result(List.of(new PlaceResolver.Place(
                        stop.name(), 31, 121, "GCJ02", source)), null);
            });
            var query = normalize("先去甲再去乙最后回甲", List.of("甲", "乙", "甲"), null);
            var plan = queries.resolve(query);
            assertEquals(List.of("甲", "乙"), calls);
            assertEquals(List.of("s1", "s2", "s3"), plan.stops().stream().map(NavigationQueries.Stop::id).toList());
            assertEquals(source, plan.stops().getFirst().result().places().getFirst().evidenceRef());
            calls.clear();
            var updated = queries.refine(plan, "s2", "丙");
            assertEquals(List.of("丙"), calls);
            assertEquals("丙", updated.stops().get(1).query().name());
            assertEquals(plan.stops().getFirst(), updated.stops().getFirst());
            assertThrows(IllegalArgumentException.class, () -> queries.refine(plan, "expired", "丁"));
            assertEquals(1, calls.size());
        }
    }

    @Test void savedReferencesNeverGoToThePlaceProvider() {
        var queries = new NavigationQueries(stop -> { throw new AssertionError("saved ref queried"); });
        assertEquals("home", queries.resolve(normalize("回家", List.of("家"), null)).stops().getFirst().result().savedRef());
    }
}
