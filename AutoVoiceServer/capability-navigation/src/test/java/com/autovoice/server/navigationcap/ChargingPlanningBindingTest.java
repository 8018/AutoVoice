package com.autovoice.server.navigationcap;

import com.autovoice.server.navigation.ChargingPlanningKernel.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** Real facade -> production kernel; only the future trusted data adapter is a synthetic fixture. */
class ChargingPlanningBindingTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Instant NOW = Instant.parse("2026-12-01T08:00:00Z");
    static <T> Fact<T> fact(T value, String unit) {
        return new Fact<>(value,unit,"synthetic-provider",NOW.minusSeconds(1),NOW,"vehicle-v1","route-v1",true);
    }
    static Fact<BigDecimal> number(String value, String unit) { return fact(new BigDecimal(value),unit); }
    static final Place DEST = new Place("dest","北京南站",39.865,116.379,"GCJ02");
    static final Place STATION = new Place("station","公开测试充电站",39.9,116.4,"GCJ02");
    static Stop station() { return new Stop(fact(STATION,"place"),StopType.CHARGE,fact("CCS2","connector"),
        number("100","kW"),fact(true,"boolean"),null,number("15000","Wh"),null,null); }
    static Vehicle vehicle() { return new Vehicle(number("50000","Wh"),number("50","percent"),
        fact("CCS2","connector"),number("100","kW")); }
    static Snapshot snapshot() { return new Snapshot("input-v1","vehicle-v1","route-v1",Set.of("synthetic-provider"),
        fact(DEST,"place"),fact("remaining-route","route"),vehicle(),List.of(new Option("option1",List.of(station()),
            List.of(number("20000","Wh"),number("10000","Wh"))))); }
    static Snapshot withVehicle(Snapshot s, Vehicle v) { return new Snapshot(s.inputVersion(),s.vehicleVersion(),s.routeVersion(),
        s.allowedSources(),s.destination(),s.remainingRoute(),v,s.options()); }
    static Snapshot withOptions(Snapshot s,List<Option> options) { return new Snapshot(s.inputVersion(),s.vehicleVersion(),s.routeVersion(),
        s.allowedSources(),s.destination(),s.remainingRoute(),s.vehicle(),options); }
    static JsonNode resolve(Snapshot snapshot,String mode,String extra) throws Exception {
        return resolve(new ChargingInputProvider(()->snapshot,Clock.fixed(NOW,ZoneOffset.UTC)),mode,extra);
    }
    static JsonNode resolve(ChargingInputProvider provider,String mode,String extra) throws Exception {
        var facade = new NavigationToolFacade(Map.of(),(name,args)->{throw new AssertionError("No hidden map calls");},provider);
        return JSON.readTree(facade.resolve("{\"destinations\":[\"北京南站\"],\"chargingPlan\":{\"mode\":\""+mode+"\""+extra+"}}"));
    }
    static JsonNode draft(JsonNode result) { assertFalse(result.path("blocked").asBoolean(),result.toString());
        assertEquals(1,result.path("chargingDrafts").size(),result.toString());return result.path("chargingDrafts").get(0); }
    static void blocked(JsonNode result) {assertTrue(result.path("blocked").asBoolean(),result.toString());assertFalse(result.has("chargingDrafts"));}

    @Test void h02CompatibleAlongRouteIsAReadOnlySyntheticCandidateWithUnknownAvailability() throws Exception {
        var d=draft(resolve(snapshot(),"along_route_compatible",""));
        assertTrue(d.path("synthetic").asBoolean());assertTrue(d.path("readOnly").asBoolean());assertTrue(d.path("requiresConfirmation").asBoolean());
        assertEquals("UNKNOWN",d.path("stops").get(0).path("availability").asText());assertFalse(d.has("command"));
    }
    @Test void h03ComputesEveryLegAndExactArrivalTwentyPercent() throws Exception {
        var d=draft(resolve(snapshot(),"arrival_soc",",\"minimumArrivalSoc\":20"));
        assertEquals(0,new BigDecimal("10000").compareTo(d.path("arrivalWh").decimalValue()));
        assertEquals(0,new BigDecimal("20").compareTo(d.path("arrivalSocPercent").decimalValue()));
        assertEquals("input-v1",d.path("inputVersion").asText());assertFalse(d.has("chargingDuration"));
    }
    @Test void h04PreservesChargeThenRestAndExplicitMinimumStay() throws Exception {
        var rest=new Stop(fact(new Place("rest","公开测试休息区",39.88,116.38,"GCJ02"),"place"),StopType.REST,
            null,null,null,null,null,fact(true,"boolean"),fact(15,"minutes"));
        var s=withOptions(snapshot(),List.of(new Option("with-rest",List.of(station(),rest),
            List.of(number("20000","Wh"),number("5000","Wh"),number("5000","Wh")))));
        var d=draft(resolve(s,"charge_and_rest",",\"minimumArrivalSoc\":20,\"minimumRestMinutes\":15,\"stopOrder\":\"charge_then_rest\""));
        assertEquals("CHARGE",d.path("stops").get(0).path("type").asText());
        assertEquals("REST",d.path("stops").get(1).path("type").asText());assertEquals(15,d.path("stops").get(1).path("restMinutes").asInt());
        var reversed=withOptions(s,List.of(new Option("reverse",List.of(rest,station()),
            List.of(number("5000","Wh"),number("15000","Wh"),number("10000","Wh")))));
        blocked(resolve(reversed,"charge_and_rest",",\"minimumRestMinutes\":15,\"stopOrder\":\"charge_then_rest\""));
        var reversedDraft=draft(resolve(reversed,"charge_and_rest",",\"minimumRestMinutes\":15,\"stopOrder\":\"rest_then_charge\""));
        assertEquals("REST",reversedDraft.path("stops").get(0).path("type").asText());
    }
    @Test void missingVehicleAndUntrustedOrWrongUnitFactsCannotPlan() throws Exception {
        blocked(resolve((Snapshot)null,"arrival_soc",",\"minimumArrivalSoc\":20"));
        for(var f:List.of(new Fact<>(new BigDecimal("50"),"percent","model",NOW,NOW,"vehicle-v1","route-v1",true),
                new Fact<>(new BigDecimal("50"),"Wh","synthetic-provider",NOW,NOW,"vehicle-v1","route-v1",true))) {
            var v=vehicle();blocked(resolve(withVehicle(snapshot(),new Vehicle(v.capacityWh(),f,v.connector(),v.minimumPowerKw())),"arrival_soc",",\"minimumArrivalSoc\":20"));
        }
        var v=vehicle();blocked(resolve(withVehicle(snapshot(),new Vehicle(v.capacityWh(),null,v.connector(),v.minimumPowerKw())),"arrival_soc",",\"minimumArrivalSoc\":20"));
    }
    @Test void everySegmentMustBeReachableAndChargingCannotExceedCapacity() throws Exception {
        for(var legs:List.of(List.of(number("25001","Wh"),number("1","Wh")),List.of(number("-1","Wh"),number("1","Wh")),
                List.of(number("1","Wh")))) blocked(resolve(withOptions(snapshot(),List.of(new Option("bad",List.of(station()),legs))),"arrival_soc",",\"minimumArrivalSoc\":20"));
        var c=station();var tooMuch=new Stop(c.place(),c.type(),c.connector(),c.powerKw(),c.alongRoute(),c.available(),number("50001","Wh"),null,null);
        blocked(resolve(withOptions(snapshot(),List.of(new Option("over",List.of(tooMuch),snapshot().options().get(0).segmentWh()))),"arrival_soc",",\"minimumArrivalSoc\":20"));
    }
    @Test void thresholdComparisonDoesNotRoundNineteenPointNineNineEightUp() throws Exception {
        var s=snapshot();draft(resolve(withOptions(s,List.of(new Option("direct",List.of(),List.of(number("15000","Wh"))))),"arrival_soc",",\"minimumArrivalSoc\":20"));
        blocked(resolve(withOptions(s,List.of(new Option("direct",List.of(),List.of(number("15001","Wh"))))),"arrival_soc",",\"minimumArrivalSoc\":20"));
    }
    @Test void sourceValidityBoundaryFutureAndVersionAreCheckedIndividually() throws Exception {
        draft(resolve(snapshot(),"arrival_soc",",\"minimumArrivalSoc\":20"));
        var v=vehicle();var original=v.socPercent();
        for(var f:List.of(new Fact<>(original.value(),original.unit(),original.source(),NOW.minusSeconds(2),NOW.minusNanos(1),"vehicle-v1","route-v1",true),
            new Fact<>(original.value(),original.unit(),original.source(),NOW.plusNanos(1),NOW.plusSeconds(1),"vehicle-v1","route-v1",true),
            new Fact<>(original.value(),original.unit(),original.source(),NOW,NOW,"old-vehicle","route-v1",true)))
            blocked(resolve(withVehicle(snapshot(),new Vehicle(v.capacityWh(),f,v.connector(),v.minimumPowerKw())),"arrival_soc",",\"minimumArrivalSoc\":20"));
    }
    @Test void compatibilityAndRestConditionsAreNeverDropped() throws Exception {
        var v=vehicle();blocked(resolve(withVehicle(snapshot(),new Vehicle(v.capacityWh(),v.socPercent(),fact("other","connector"),v.minimumPowerKw())),"along_route_compatible",""));
        blocked(resolve(withVehicle(snapshot(),new Vehicle(v.capacityWh(),v.socPercent(),v.connector(),number("101","kW"))),"along_route_compatible",""));
        blocked(resolve(snapshot(),"charge_and_rest",",\"minimumRestMinutes\":15"));
        blocked(resolve(snapshot(),"charge_and_rest",""));
    }
    @Test void changedProviderSnapshotCannotPublishOldDraft() throws Exception {
        var count=new java.util.concurrent.atomic.AtomicInteger();var current=snapshot();
        var changed=new Snapshot("input-v2",current.vehicleVersion(),current.routeVersion(),current.allowedSources(),current.destination(),current.remainingRoute(),current.vehicle(),current.options());
        blocked(resolve(new ChargingInputProvider(()->count.getAndIncrement()==0?current:changed,Clock.fixed(NOW,ZoneOffset.UTC)),"arrival_soc",",\"minimumArrivalSoc\":20"));
        assertTrue(count.get()>=2,"must recheck trusted version after calculation");
    }
    @Test void modelSuppliedTelemetryCannotReplaceUnavailableProvider() throws Exception {
        blocked(resolve((Snapshot)null,"arrival_soc",",\"minimumArrivalSoc\":20,\"soc\":100,\"capacityWh\":50000"));
    }
    @Test void draftShowsEnergyAssumptionsAndPerFactProvenanceInsteadOfReachabilityPromise() throws Exception {
        var d=draft(resolve(snapshot(),"arrival_soc",",\"minimumArrivalSoc\":20"));
        assertEquals(50000,d.path("capacityWh").asInt());assertEquals(50,d.path("initialSocPercent").asInt());
        assertEquals(20000,d.path("segmentWh").get(0).asInt());assertEquals(10000,d.path("segmentWh").get(1).asInt());
        assertEquals(20,d.path("minimumArrivalSoc").asInt());assertFalse(d.path("assumptions").isEmpty());
        assertTrue(d.path("evidence").isArray());assertTrue(d.path("evidence").size()>=10);
        for(var e:d.path("evidence")) {assertEquals("synthetic-provider",e.path("source").asText());assertTrue(e.has("sampledAt"));assertTrue(e.has("validUntil"));}
    }
    @Test void unavailableAndStaleAvailabilityRemainSeparateFromCompatibility() throws Exception {
        var c=station();var stale=new Fact<>(true,"boolean","synthetic-provider",NOW.minusSeconds(2),NOW.minusSeconds(1),"vehicle-v1","route-v1",true);
        for(var available:List.of(fact(false,"boolean"),stale)) {
            var s=new Stop(c.place(),c.type(),c.connector(),c.powerKw(),c.alongRoute(),available,c.chargeWh(),null,null);
            var d=draft(resolve(withOptions(snapshot(),List.of(new Option("station",List.of(s),snapshot().options().get(0).segmentWh()))),"along_route_compatible",""));
            assertEquals(available==stale?"UNKNOWN":"UNAVAILABLE",d.path("stops").get(0).path("availability").asText());
        }
    }
    @Test void changedRequestedDestinationCannotReuseStableOldRouteSnapshot() throws Exception {
        var provider=new ChargingInputProvider(ChargingPlanningBindingTest::snapshot,Clock.fixed(NOW,ZoneOffset.UTC));
        var facade=new NavigationToolFacade(Map.of(),(name,args)->{throw new AssertionError();},provider);
        blocked(JSON.readTree(facade.resolve("{\"destinations\":[\"北京西站\"],\"chargingPlan\":{\"mode\":\"arrival_soc\",\"minimumArrivalSoc\":20}}")));
    }
    @Test void explicitConditionsCannotBeIgnoredByChoosingAnotherMode() throws Exception {
        blocked(resolve(snapshot(),"along_route_compatible",",\"minimumArrivalSoc\":90"));
        blocked(resolve(snapshot(),"arrival_soc",",\"minimumArrivalSoc\":20,\"minimumRestMinutes\":15"));
        blocked(resolve(snapshot(),"along_route_compatible",",\"minimumRestMinutes\":15"));
    }
    @Test void malformedOptionalAvailabilityDoesNotEraseVerifiedCompatibility() throws Exception {
        var c=station();var bad=new Fact<>(true,"boolean",null,NOW,NOW,"vehicle-v1","route-v1",true);
        var s=new Stop(c.place(),c.type(),c.connector(),c.powerKw(),c.alongRoute(),bad,c.chargeWh(),null,null);
        var d=draft(resolve(withOptions(snapshot(),List.of(new Option("station",List.of(s),snapshot().options().get(0).segmentWh()))),"along_route_compatible",""));
        assertEquals("UNKNOWN",d.path("stops").get(0).path("availability").asText());
    }
    @Test void chargingBranchMustNotBypassAdditionalPlaceOrRouteConditions() throws Exception {
        var facade=new NavigationToolFacade(Map.of(),(name,args)->{throw new AssertionError();},
            new ChargingInputProvider(ChargingPlanningBindingTest::snapshot,Clock.fixed(NOW,ZoneOffset.UTC)));
        for(String extra:List.of(
            ",\"constraints\":[{\"brand\":\"特来电\",\"feature\":\"桩空闲\"}]",
            ",\"routePreviewPreference\":\"AVOID_HIGHWAYS\"",
            ",\"city\":\"上海\""))
            blocked(JSON.readTree(facade.resolve("{\"destinations\":[\"北京南站\"],\"chargingPlan\":{\"mode\":\"along_route_compatible\"}"+extra+"}")));
    }
}
