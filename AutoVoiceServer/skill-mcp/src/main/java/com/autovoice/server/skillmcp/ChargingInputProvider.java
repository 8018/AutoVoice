package com.autovoice.server.skillmcp;

import com.autovoice.server.navigation.ChargingPlanningKernel.Snapshot;
import java.time.Clock;
import java.util.function.Supplier;

/** The default deliberately has no vehicle authority. A future adapter must be bound to an authenticated session. */
record ChargingInputProvider(Supplier<Snapshot> current, Clock clock) {
    static final ChargingInputProvider UNAVAILABLE = new ChargingInputProvider(() -> null, Clock.systemUTC());
}
