package com.autovoice.business.navigation

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class NavigationMapLifecycleTest {
    private val session = NavigationRouteSession { 0L }
    private val trip = NavigationTrip(NavigationTarget("终点", 30.0, 120.0))
    private val start = MapStart("trip", "plan", "original")
    private val identity = MapTripIdentity("trip", 1, "original")
    private var saved: PendingMapStart? = PendingMapStart("op", start)
    private val claims = mutableListOf<String>()
    private val stops = mutableListOf<MapTripIdentity>()
    private var observed: MapObservation = MapObservation.Unknown
    private val scheduler = object : EditScheduler, MapTimer {
        override fun elapsedMs() = 0L
        override fun isMainThread() = true
        override fun removeCallbacks(task: Runnable) {}
        override fun postDelayed(task: Runnable, delayMs: Long) {}
        override fun dispatch(onClosed: () -> Unit, action: () -> Unit) = action()
    }
    private val adapter = object : NavigationMapPort {
        override fun plan(request: MapPlanRequest) = false
        override fun start(request: MapStart, authorize: MapAuthorization) = error("Recovery cannot start a map")
        override fun reconcile(start: MapStart) = observed
        override fun stop(operationId: String, identity: MapTripIdentity): Boolean {
            assertEquals(identity, saved?.stopTarget)
            return stops.add(identity)
        }
        override fun search(operationId: String, identity: MapTripIdentity, category: MapAlongCategory) = false
        override fun setGuidanceMuted(muted: Boolean) = false
        override fun setGuidanceVolume(volume: Float) = false
        override fun applyView(action: MapViewAction) = false
        override fun close() {}
    }
    private val edits = NavigationEditCoordinator(
        session, scheduler, { adapter }, { trip.destination }, { true }, { "key" },
        { session.snapshot.active?.trip }, { null }, { false }, { _, _, _ -> error("unexpected handoff") },
        {}, { null }, Int::toString, Int::toString,
    )
    private val journal = object : MapStartStore {
        override fun read() = saved
        override fun write(value: PendingMapStart?): Boolean { saved = value; return true }
    }
    private val operations = object : MapOperationSink {
        override fun claimLaunch(operationId: String) = claims.add(operationId)
        override fun begin(operation: MapOperation) = operation.name
        override fun finish(id: String?, outcome: MapOutcome) {}
    }
    private val lifecycle = NavigationMapLifecycle(
        session, operations, scheduler, journal, edits, { adapter }, { _, _ -> }, { null }, {}, { _, _ -> },
    )

    @Test fun recoveryWaitsForExactReceiptBeforeCommittingDeferredStopOnce() {
        lifecycle.restore()
        lifecycle.stop()
        assertEquals(listOf("op"), claims)
        assertTrue(stops.isEmpty())
        lifecycle.onMapEvent(NavigationMapEvent.Started(start.copy(tripId = "other")))
        assertTrue(stops.isEmpty())
        observed = MapObservation.Active(identity, MapActiveTrip(identity, trip))
        lifecycle.reconcile()
        lifecycle.stop()
        assertEquals(listOf(identity), stops)
        lifecycle.onMapEvent(NavigationMapEvent.Arrived(identity.copy(revision = 2)))
        assertNotNull(saved)
        lifecycle.onMapEvent(NavigationMapEvent.Arrived(identity))
        assertNull(saved)
        assertNull(session.snapshot.active)
    }

    @Test fun persistedStopNeverTransfersToANewPathOrRepeats() {
        saved = saved!!.copy(stopId = "stop", stopTarget = identity)
        observed = MapObservation.Active(identity.copy(pathId = "another"))
        lifecycle.restore()
        assertNull(session.snapshot.active)
        observed = MapObservation.Active(identity, MapActiveTrip(identity, trip))
        lifecycle.reconcile()
        lifecycle.stop()
        assertEquals("stop", session.snapshot.stopping)
        assertTrue(stops.isEmpty())
    }
}
