package com.autovoice.server.navigation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.ArrayList;
import java.util.LinkedHashSet;

/** Values originate in a server-installed provider, never in model arguments. */
public final class ChargingPlanningKernel {
    private ChargingPlanningKernel() { }
    public enum Mode { ALONG_ROUTE_COMPATIBLE, ARRIVAL_SOC, CHARGE_AND_REST }
    public enum StopType { CHARGE, REST, CHARGE_AND_REST }
    public enum StopOrder { CHARGE_THEN_REST, REST_THEN_CHARGE, COMBINED }
    public enum Availability { AVAILABLE, UNAVAILABLE, UNKNOWN }
    public record Fact<T>(T value, String unit, String source, Instant sampledAt, Instant validUntil,
                          String vehicleVersion, String routeVersion, boolean synthetic) { }
    public record Place(String id, String label, double latitude, double longitude, String coordinateSystem) { }
    public record Vehicle(Fact<BigDecimal> capacityWh, Fact<BigDecimal> socPercent,
                          Fact<String> connector, Fact<BigDecimal> minimumPowerKw) { }
    public record Stop(Fact<Place> place, StopType type, Fact<String> connector, Fact<BigDecimal> powerKw,
                       Fact<Boolean> alongRoute, Fact<Boolean> available, Fact<BigDecimal> chargeWh,
                       Fact<Boolean> restFacility, Fact<Integer> restMinutes) { }
    public record Option(String id, List<Stop> stops, List<Fact<BigDecimal>> segmentWh) {
        public Option { stops = List.copyOf(stops); segmentWh = List.copyOf(segmentWh); }
    }
    public record Snapshot(String inputVersion, String vehicleVersion, String routeVersion,
                           Set<String> allowedSources, Fact<Place> destination, Fact<String> remainingRoute,
                           Vehicle vehicle, List<Option> options) {
        public Snapshot { allowedSources = Set.copyOf(allowedSources); options = List.copyOf(options); }
    }
    public record Request(Mode mode, BigDecimal minimumArrivalSoc, Integer minimumRestMinutes, StopOrder stopOrder) { }
    public record Step(Place place, StopType type, BigDecimal chargeWh, Integer restMinutes,
                       Availability availability) { }
    public record FactEvidence(String field, String unit, String source, Instant sampledAt, Instant validUntil, boolean synthetic) { }
    public record EnergyAssumptions(BigDecimal capacityWh, BigDecimal initialSocPercent, List<BigDecimal> segmentWh,
                                    BigDecimal minimumArrivalSoc, Integer minimumRestMinutes) { }
    public record Draft(String optionId, Mode mode, Place destination, List<Step> stops,
                        BigDecimal arrivalWh, BigDecimal arrivalSocPercent, String inputVersion,
                        String vehicleVersion, String routeVersion, Instant validUntil,
                        Set<String> sources, boolean synthetic, boolean requiresConfirmation, boolean readOnly,
                        EnergyAssumptions energy, List<FactEvidence> evidence, List<String> assumptions) { }
    public record Result(List<Draft> drafts, List<String> unmet) { }

    /** No I/O, clock reads, route inference, default telemetry or charging-time model. */
    public static Result plan(Request request, Snapshot snapshot, Instant now) {
        var drafts = new ArrayList<Draft>(); var unmet = new LinkedHashSet<String>();
        if (request == null || request.mode() == null || snapshot == null || now == null)
            return new Result(List.of(), List.of("trusted_inputs_missing"));
        if (blank(snapshot.inputVersion()) || blank(snapshot.vehicleVersion()) || blank(snapshot.routeVersion()) ||
                snapshot.vehicle() == null || snapshot.allowedSources().isEmpty())
            return new Result(List.of(), List.of("trusted_context_missing"));
        BigDecimal threshold = request.minimumArrivalSoc();
        if ((request.mode() == Mode.ALONG_ROUTE_COMPATIBLE && threshold != null) ||
                (request.mode() != Mode.CHARGE_AND_REST && (request.minimumRestMinutes() != null || request.stopOrder() != null)))
            return new Result(List.of(), List.of("request_conditions_require_another_mode"));
        if ((request.mode() == Mode.ARRIVAL_SOC && threshold == null) || (threshold != null &&
                (!numeric(threshold) || threshold.signum() < 0 || threshold.compareTo(BigDecimal.valueOf(100)) > 0)))
            return new Result(List.of(), List.of("arrival_soc_invalid"));
        if (request.mode() == Mode.CHARGE_AND_REST && (request.minimumRestMinutes() == null || request.minimumRestMinutes() <= 0 || request.stopOrder() == null))
            return new Result(List.of(), List.of("rest_duration_or_order_missing"));
        if (snapshot.options().isEmpty() || snapshot.options().size() > 20 ||
                snapshot.options().stream().map(Option::id).distinct().count() != snapshot.options().size())
            return new Result(List.of(), List.of("route_options_missing_or_ambiguous"));
        for (Option option : snapshot.options()) {
            try {
                var proof = new Proof(snapshot, now);
                Place destination = place(proof.get(snapshot.destination(), "place", "destination"));
                if (blank(proof.get(snapshot.remainingRoute(), "route", "remaining_route"))) throw invalid("remaining_route_missing");
                if (blank(option.id()) || option.stops().size() > 4) throw invalid("itinerary_invalid");
                if (request.mode() == Mode.CHARGE_AND_REST) {
                    List<StopType> expected = switch(request.stopOrder()) {
                        case CHARGE_THEN_REST -> List.of(StopType.CHARGE, StopType.REST);
                        case REST_THEN_CHARGE -> List.of(StopType.REST, StopType.CHARGE);
                        case COMBINED -> List.of(StopType.CHARGE_AND_REST);
                    };
                    if (!option.stops().stream().map(Stop::type).toList().equals(expected)) throw invalid("requested_stop_order_unsatisfied");
                }
                boolean energy = request.mode() != Mode.ALONG_ROUTE_COMPATIBLE;
                var vehicle = snapshot.vehicle();
                BigDecimal capacity = null, remaining = null, initialSoc = null;
                if (energy) {
                    capacity = number(proof.get(vehicle.capacityWh(), "Wh", "capacity"), true, "capacity");
                    var soc = number(proof.get(vehicle.socPercent(), "percent", "soc"), false, "soc");
                    initialSoc = soc;
                    if (soc.compareTo(BigDecimal.valueOf(100)) > 0) throw invalid("soc_out_of_range");
                    remaining = capacity.multiply(soc).movePointLeft(2);
                    if (option.segmentWh().size() != option.stops().size() + 1) throw invalid("segment_energy_missing");
                }
                var steps = new ArrayList<Step>(); boolean hasCharge = false, hasRest = false;
                for (int i = 0; i < option.stops().size(); i++) {
                    Stop stop = option.stops().get(i);
                    if (stop.type() == null) throw invalid("stop_type_missing");
                    Place target = place(proof.get(stop.place(), "place", "stop_place"));
                    if (energy) remaining = consume(remaining, proof, option.segmentWh().get(i));
                    BigDecimal charge = null; Integer restMinutes = null;
                    Availability available = Availability.UNKNOWN;
                    if (stop.type() != StopType.REST) {
                        hasCharge = true;
                        String connector = proof.get(vehicle.connector(), "connector", "vehicle_connector");
                        String stationConnector = proof.get(stop.connector(), "connector", "station_connector");
                        if (blank(connector) || !connector.equals(stationConnector)) throw invalid("connector_incompatible");
                        var minimumPower = number(proof.get(vehicle.minimumPowerKw(), "kW", "minimum_power"), true, "minimum_power");
                        var power = number(proof.get(stop.powerKw(), "kW", "station_power"), true, "station_power");
                        if (power.compareTo(minimumPower) < 0) throw invalid("power_incompatible");
                        if (!Boolean.TRUE.equals(proof.get(stop.alongRoute(), "boolean", "along_route"))) throw invalid("along_route_unverified");
                        // Availability is independent of compatibility. Missing/expired evidence is UNKNOWN.
                        if (proof.valid(stop.available(), "boolean")) available = proof.get(stop.available(), "boolean", "availability")
                            ? Availability.AVAILABLE : Availability.UNAVAILABLE;
                        if (energy) {
                            charge = number(proof.get(stop.chargeWh(), "Wh", "charge_energy"), true, "charge_energy");
                            remaining = remaining.add(charge);
                            if (remaining.compareTo(capacity) > 0) throw invalid("battery_capacity_exceeded");
                        }
                    }
                    if (stop.type() != StopType.CHARGE) {
                        hasRest = true;
                        if (!Boolean.TRUE.equals(proof.get(stop.restFacility(), "boolean", "rest_facility"))) throw invalid("rest_facility_unverified");
                        restMinutes = proof.get(stop.restMinutes(), "minutes", "rest_duration");
                        if (restMinutes <= 0 || (request.minimumRestMinutes() != null && restMinutes < request.minimumRestMinutes()))
                            throw invalid("rest_duration_unsatisfied");
                    }
                    steps.add(new Step(target, stop.type(), charge, restMinutes, available));
                }
                if (request.mode() == Mode.ALONG_ROUTE_COMPATIBLE && !hasCharge) throw invalid("compatible_station_missing");
                if (request.mode() == Mode.CHARGE_AND_REST && (!hasCharge || !hasRest)) throw invalid("charge_and_rest_missing");
                BigDecimal arrivalSoc = null;
                if (energy) {
                    remaining = consume(remaining, proof, option.segmentWh().get(option.stops().size()));
                    // Compare Wh exactly before any display rounding.
                    if (threshold != null && remaining.compareTo(capacity.multiply(threshold).movePointLeft(2)) < 0)
                        throw invalid("arrival_soc_unsatisfied");
                    arrivalSoc = remaining.multiply(BigDecimal.valueOf(100)).divide(capacity, 9, RoundingMode.DOWN).stripTrailingZeros();
                }
                drafts.add(new Draft(option.id(), request.mode(), destination, List.copyOf(steps), remaining, arrivalSoc,
                    snapshot.inputVersion(), snapshot.vehicleVersion(), snapshot.routeVersion(), proof.validUntil,
                    Set.copyOf(proof.sources), proof.synthetic, true, true,
                    new EnergyAssumptions(capacity, initialSoc, energy ? option.segmentWh().stream().map(Fact::value).toList() : List.of(),
                        threshold, request.minimumRestMinutes()), List.copyOf(proof.evidence),
                    List.of("到达电量依赖所列分段能耗和计划补入电量，不是实际可达保证。",
                        "兼容不代表有空闲充电桩；未估算充电时长，执行前必须重新核验。")));
            } catch (Invalid invalid) { unmet.add(invalid.getMessage()); }
        }
        return new Result(List.copyOf(drafts), List.copyOf(unmet));
    }

    private static BigDecimal consume(BigDecimal remaining, Proof proof, Fact<BigDecimal> segment) {
        var result = remaining.subtract(number(proof.get(segment, "Wh", "segment_energy"), false, "segment_energy"));
        if (result.signum() < 0) throw invalid("segment_unreachable");
        return result;
    }
    private static BigDecimal number(BigDecimal value, boolean positive, String field) {
        if (!numeric(value) || value.signum() < 0 || (positive && value.signum() == 0)) throw invalid(field + "_invalid");
        return value;
    }
    private static boolean numeric(BigDecimal value) { return value != null && value.precision() <= 30 && Math.abs((long)value.scale()) <= 9; }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static Place place(Place value) {
        if (value == null || blank(value.id()) || blank(value.label()) || !Double.isFinite(value.latitude()) ||
            !Double.isFinite(value.longitude()) || Math.abs(value.latitude()) > 90 || Math.abs(value.longitude()) > 180 ||
            !("GCJ02".equals(value.coordinateSystem()) || "WGS84".equals(value.coordinateSystem()))) throw invalid("place_invalid");
        return value;
    }
    private static Invalid invalid(String code) { return new Invalid(code); }
    private static final class Invalid extends RuntimeException { Invalid(String code) { super(code); } }
    private static final class Proof {
        final Snapshot snapshot; final Instant now; Instant validUntil = Instant.MAX;
        final Set<String> sources = new LinkedHashSet<>(); boolean synthetic;
        final List<FactEvidence> evidence = new ArrayList<>();
        Proof(Snapshot snapshot, Instant now) { this.snapshot=snapshot; this.now=now; }
        boolean valid(Fact<?> fact, String unit) {
            return fact != null && fact.value() != null && unit.equals(fact.unit()) && !blank(fact.source()) && snapshot.allowedSources().contains(fact.source()) &&
                fact.sampledAt() != null && fact.validUntil() != null && !fact.sampledAt().isAfter(now) &&
                !fact.validUntil().isBefore(now) && !fact.validUntil().isBefore(fact.sampledAt()) &&
                snapshot.vehicleVersion().equals(fact.vehicleVersion()) && snapshot.routeVersion().equals(fact.routeVersion());
        }
        <T> T get(Fact<T> fact, String unit, String field) {
            if (!valid(fact, unit)) throw invalid(field + "_unverified");
            if (fact.validUntil().isBefore(validUntil)) validUntil=fact.validUntil();
            evidence.add(new FactEvidence(field, unit, fact.source(), fact.sampledAt(), fact.validUntil(), fact.synthetic()));
            sources.add(fact.source()); synthetic |= fact.synthetic(); return fact.value();
        }
    }
}
