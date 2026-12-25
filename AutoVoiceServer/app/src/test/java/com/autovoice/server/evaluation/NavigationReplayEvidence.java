package com.autovoice.server.evaluation;

import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.navigationmodel.NavigationAttributeSource;
import com.autovoice.server.navigation.NavigationAttributeVerifier.Evidence;
import com.autovoice.server.navigation.NavigationAttributeVerifier.Kind;
import com.autovoice.server.navigation.NavigationAttributeVerifier.Place;
import com.autovoice.server.navigation.NavigationAttributeVerifier.Query;
import com.autovoice.server.navigation.NavigationAttributeVerifier.Snapshot;
import com.autovoice.server.navigation.NavigationAttributeVerifier.Truth;
import com.autovoice.server.navigationmodel.NavigationChargingSource;
import com.autovoice.server.navigationmodel.NavigationChargingSource.Prepared;
import com.autovoice.server.navigation.ChargingPlanningKernel;
import com.autovoice.server.navigation.ChargingPlanningKernel.Fact;
import com.autovoice.server.navigation.ChargingPlanningKernel.Mode;
import com.autovoice.server.navigation.ChargingPlanningKernel.Option;
import com.autovoice.server.navigation.ChargingPlanningKernel.Request;
import com.autovoice.server.navigation.ChargingPlanningKernel.Vehicle;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Pre-existing local choices and first-party observations. None of these fixture providers can
 * return a proposal or a verdict. The real verifier and charging kernel derive both from facts.
 */
final class NavigationReplayEvidence {
    private static final String AUTHORITY = "replay-authority";
    private static final Instant T0 = Instant.parse("2026-12-15T02:00:00Z");
    private final String id, variant;
    private final AtomicInteger prepared = new AtomicInteger(), refreshed = new AtomicInteger();
    private volatile Instant now = T0;
    final Clock clock = new Clock() {
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(now,zone); }
        public Instant instant() { return now; }
    };

    NavigationReplayEvidence(String id,String variant) {
        this.id = id;
        this.variant = variant;
    }

    void beforeReview() {
        if (variant.endsWith("-expired")) now = T0.plusSeconds(61);
    }

    void verifyCalls() {
        assertEquals(attributes.supports("") || charging.supports("") ? 1 : 0,prepared.get(),"snapshot reads");
        assertEquals(id.equals("A05") && !variant.equals("session") ? 1 : 0,refreshed.get(),"fresh reads");
    }

    private Evidence proof(String place,String field,Truth value) {
        return new Evidence(place,field,"",value,Kind.OBSERVATION,AUTHORITY,T0.minusSeconds(1),
                T0.plusSeconds(60),"v1","Asia/Shanghai",false);
    }

    private Snapshot places(boolean refresh) {
        boolean conditional = id.equals("A05");
        boolean list = id.equals("G06") || id.equals("G07") || id.equals("G08");
        var query = new Query(conditional ? "咖啡厅" : "样例","北京","","","","",conditional);
        var places = new ArrayList<Place>();
        for (var key : list ? List.of("A","B","C") : List.of("A")) {
            String name = conditional ? "公开测试咖啡厅" : "地点"+key;
            boolean closed = refresh && variant.equals("attribute-changed");
            places.add(new Place(
                    key,name,39.9,116.4 + places.size()*0.01,"GCJ02","","",
                    proof(key,"identity",Truth.TRUE),List.of(proof(key,"openNow",closed ? Truth.FALSE : Truth.TRUE))));
        }
        return new Snapshot(query,"v1",Set.of(AUTHORITY),places);
    }

    final NavigationAttributeSource attributes = new NavigationAttributeSource() {
        public boolean supports(String text) {
            return switch (id) {
                case "G06","G08" -> !Set.of("voice","text").contains(variant);
                case "G07","A03","A04" -> true;
                case "A05" -> variant.startsWith("attribute-");
                default -> false;
            };
        }

        public CompletableFuture<Snapshot> prepare(
                SessionContext context,String text) {
            assertEquals("fixture",context.owner());
            prepared.incrementAndGet();
            return CompletableFuture.completedFuture(places(false));
        }

        public CompletableFuture<Snapshot> current(
                SessionContext context,Query query) {
            assertEquals("fixture",context.owner());
            refreshed.incrementAndGet();
            return CompletableFuture.completedFuture(variant.equals("attribute-unavailable") ? null : places(true));
        }
    };

    private static <T> Fact<T> fact(T value,String unit) {
        return new Fact<>(value,unit,AUTHORITY,T0.minusSeconds(1),T0.plusSeconds(60),"v1","r1",false);
    }

    private static Fact<BigDecimal> amount(int value,String unit) {
        return fact(BigDecimal.valueOf(value),unit);
    }

    private Prepared vehicle(boolean refresh) {
        // Sufficient energy allows an arrival-SOC request without a charging stop.
        String change = refresh ? variant : "";
        var request = new Request(Mode.ARRIVAL_SOC,BigDecimal.valueOf(20),null,null);
        var destination = new ChargingPlanningKernel.Place("dest","北京南站",39.86,116.37,"GCJ02");
        var vehicle = new Vehicle(amount(50000,"Wh"),amount(change.equals("vehicle") ? 40 : 50,"percent"),
                fact("CCS2","connector"),amount(100,"kW"));
        var route = fact(change.equals("remaining") ? "changed-route" : "route","route");
        var option = new Option("one",List.of(),List.of(amount(change.equals("charging-changed") ? 6000 : 5000,"Wh")));
        return new Prepared(request,new ChargingPlanningKernel.Snapshot(change.equals("position") ? "fix2" : "fix1",
                "v1","r1",Set.of(AUTHORITY),fact(destination,"place"),route,vehicle,List.of(option)));
    }

    final NavigationChargingSource charging = new NavigationChargingSource() {
        public boolean supports(String text) { return id.equals("A05") && !variant.startsWith("attribute-"); }

        public CompletableFuture<Prepared> prepare(SessionContext context,String text) {
            assertEquals("fixture",context.owner());
            prepared.incrementAndGet();
            return CompletableFuture.completedFuture(vehicle(false));
        }

        public CompletableFuture<Prepared> current(SessionContext context,Request request) {
            assertEquals("fixture",context.owner());
            refreshed.incrementAndGet();
            return CompletableFuture.completedFuture(variant.equals("charging-unavailable") ? null : vehicle(true));
        }
    };
}
