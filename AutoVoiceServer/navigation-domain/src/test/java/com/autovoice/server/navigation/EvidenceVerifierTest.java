package com.autovoice.server.navigation;

import java.util.List;
import org.junit.jupiter.api.Test;
import static com.autovoice.server.navigation.EvidenceVerifier.*;
import static com.autovoice.server.navigation.EvidenceVerifier.Result.*;
import static com.autovoice.server.navigation.NavigationAttributeVerifier.Truth;
import static org.junit.jupiter.api.Assertions.*;

class EvidenceVerifierTest {
    @Test void attributeRecheckNeedsTheSamePlaceSourceAndCurrentOpeningConditions() {
        var data = new NavigationAttributeDialogueTest();
        var now = data.clock.instant();
        var ref = new Attribute(data.initial, "public-poi-1");
        assertEquals(VALID, revalidate(ref, data.initial, now));
        assertEquals(CHANGED, revalidate(ref, data.snapshot("v2", Truth.TRUE, false, 116.3975), now));
        assertEquals(CHANGED, revalidate(ref, data.snapshot("v1", Truth.FALSE, false, 116.3975), now));
        assertEquals(CHANGED, revalidate(ref, data.snapshot("v1", Truth.TRUE, false, 117), now));
        assertNotEquals(VALID, revalidate(ref, data.snapshot("v1", Truth.TRUE, true, 116.3975), now));
        assertEquals(EXPIRED, revalidate(ref, data.initial, now.plusSeconds(30)));
        assertEquals(UNAVAILABLE, revalidate(ref, null, now));
    }

    @Test void aChangedRemainingRouteOrBatteryPlanCannotInheritConfirmation() {
        var data = new NavigationChargingDialogueTest();
        var now = data.clock.instant();
        var snapshot = data.snapshot();
        var ref = new Charge(data.request, snapshot, "option1");
        assertEquals(VALID, revalidate(ref, data.request, snapshot, now));
        var moved = new ChargingPlanningKernel.Snapshot(snapshot.inputVersion(), snapshot.vehicleVersion(),
                snapshot.routeVersion(), snapshot.allowedSources(), snapshot.destination(), data.fact("advanced","route"),
                snapshot.vehicle(), snapshot.options());
        assertEquals(CHANGED, revalidate(ref, data.request, moved, now));
        var vehicle = snapshot.vehicle();
        var lower = new ChargingPlanningKernel.Vehicle(vehicle.capacityWh(), data.number("49","percent"),
                vehicle.connector(), vehicle.minimumPowerKw());
        var drained = new ChargingPlanningKernel.Snapshot(snapshot.inputVersion(), snapshot.vehicleVersion(),
                snapshot.routeVersion(), snapshot.allowedSources(), snapshot.destination(), snapshot.remainingRoute(),
                lower, snapshot.options());
        assertEquals(CHANGED, revalidate(ref, data.request, drained, now));
        assertEquals(CHANGED, revalidate(ref, data.request, data.options(snapshot, List.of(data.option(2))), now));
        data.available=false;
        assertEquals(CHANGED, revalidate(ref, data.request, data.snapshot(), now));
        assertEquals(EXPIRED, revalidate(ref, data.request, snapshot, now.plusSeconds(30)));
        assertEquals(UNAVAILABLE, revalidate(ref, data.request, null, now));
    }
}
