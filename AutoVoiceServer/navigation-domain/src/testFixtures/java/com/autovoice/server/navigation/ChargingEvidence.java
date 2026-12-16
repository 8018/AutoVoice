package com.autovoice.server.navigation;

import com.autovoice.server.navigation.ChargingPlanningKernel.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** Shared, controlled evidence with no session, network or transport dependencies. */
class ChargingEvidence {
    final AtomicLong now=new AtomicLong(Instant.parse("2026-12-03T00:00:00Z").toEpochMilli());
    final Clock clock=new Clock(){public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId z){return this;}public Instant instant(){return Instant.ofEpochMilli(now.get());}};
    Request request=new Request(Mode.CHARGE_AND_REST,new BigDecimal("20"),15,StopOrder.CHARGE_THEN_REST);
    boolean synthetic, available = true;
    long duration = 30_000;
    <T> Fact<T> fact(T value,String unit){return new Fact<>(value,unit,"controlled-source",clock.instant().minusSeconds(1),clock.instant().plusMillis(duration),"vehicle-v1","route-v1",synthetic);}
    Fact<BigDecimal> number(String v,String unit){return fact(new BigDecimal(v),unit);}
    Stop charge(int n){return new Stop(fact(new Place("charge"+n,"公开充电站"+n,39.9+n*.001,116.4,"GCJ02"),"place"),StopType.CHARGE,
        fact("CCS2","connector"),number("100","kW"),fact(true,"boolean"),fact(available,"boolean"),number("15000","Wh"),null,null);}
    Stop rest(){return new Stop(fact(new Place("rest","公开休息区",39.88,116.38,"WGS84"),"place"),StopType.REST,null,null,null,null,null,fact(true,"boolean"),fact(15,"minutes"));}
    Snapshot snapshot(){return new Snapshot("input-v1","vehicle-v1","route-v1",Set.of("controlled-source"),
        fact(new Place("destination","北京南站",39.865,116.379,"GCJ02"),"place"),fact("remaining-route","route"),
        new Vehicle(number("50000","Wh"),number("50","percent"),fact("CCS2","connector"),number("100","kW")),
        List.of(option(1),option(2)));}
    Option option(int n){return new Option("option"+n,List.of(charge(n),rest()),List.of(number("20000","Wh"),number("5000","Wh"),number("5000","Wh")));}
    Snapshot options(Snapshot s,List<Option> options){return new Snapshot(s.inputVersion(),s.vehicleVersion(),s.routeVersion(),s.allowedSources(),s.destination(),s.remainingRoute(),s.vehicle(),options);}
}
