package com.autovoice.voicebusiness.navigation

import com.autovoice.navigation.*
import com.autovoice.voicebusiness.dialog.TaskIdentity
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TripPreparationTest {
    private val store = SavedNavigationPlaceStore(object : SavedNavigationPlaceStore.Storage {
        val rows = mutableMapOf<String, String>()
        override fun read(key: String) = rows[key]
        override fun write(key: String, value: String?) {
            if (value == null) rows.remove(key) else rows[key] = value
        }
    })
    private var profile = "first"
    private val saved = SavedNavigationPlaces(store) { profile }
    private val gps = SavedNavigationPlace(NavigationTarget("本机标签", 30.0, 119.0), true)
    private val identity = TaskIdentity("turn", "task", 1)
    private val poi = Place("other", "乙站", Point(31.0, 120.0, Crs.GCJ02), "e2")
    private var current = identity
    private var localCalls = 0
    private var remoteCalls = 0
    private var allowed = true
    private var now = 200L
    private fun snapshot(): TripSnapshot {
        val home = requireNotNull(saved.snapshot("home"))
        val stops = listOf(home, poi, home).mapIndexed { i, place ->
            Stop("s$i", place.name, listOf(place), place.id)
        }
        return TripSnapshot(identity, Trip(Purpose.NAVIGATE, stops))
    }

    private fun converter(
        local: (NavigationTarget) -> NavigationTarget? = { null },
        gateway: ((Point) -> Point?)? = null,
    ) = TripPreparation(saved::snapshot, { it == current }, local, gateway, { now })

    private fun convert(point: NavigationTarget): NavigationTarget {
        ++localCalls
        assertEquals(NavigationCoordinateSystem.WGS84, point.coordinateSystem)
        assertNotEquals(gps.target.name, point.name)
        return point.copy(latitude = 30.01, coordinateSystem = NavigationCoordinateSystem.GCJ02)
    }

    @Test fun mixedStopsConvertOnceAndVersionCannotSurviveIdenticalRewriteOrUserChange() {
        assertNull(saved.snapshot("home"))
        store.save(profile, SavedPlaceKind.HOME, gps)
        val snapshot = snapshot()
        val service = converter(::convert)
        val ready = assertInstanceOf(Preparation.Ready::class.java, service.prepareTrip(snapshot))
        assertEquals(1, localCalls)
        assertEquals(listOf(30.01, 31.0, 30.01), (ready.trip.waypoints + ready.trip.destination).map { it.latitude })
        assertTrue(service.valid(snapshot))
        assertFalse(ready.toString().contains(gps.target.name))
        store.save(profile, SavedPlaceKind.HOME, gps)
        assertFalse(service.valid(snapshot))
        assertEquals(Preparation.Changed, service.prepareTrip(snapshot))
        profile = "other"
        assertNull(saved.snapshot("home"))
    }

    @Test fun modifyingTheAddressOrCancellingDuringConversionInvalidatesTheWholeDraft() {
        store.save(profile, SavedPlaceKind.HOME, gps)
        val snapshot = snapshot()
        val service = converter(local = {
            store.delete(profile, SavedPlaceKind.HOME)
            convert(it)
        })
        assertEquals(Preparation.Changed, service.prepareTrip(snapshot))
        store.save(profile, SavedPlaceKind.HOME, gps)
        val cancelled = converter(local = { current = current.copy(revision = 2); convert(it) })
        assertEquals(Preparation.Changed, cancelled.prepareTrip(snapshot()))
    }

    @Test fun noCoordinatesLeaveTheDeviceWithoutLivePurposeAndVersionBoundConsent() {
        store.save(profile, SavedPlaceKind.HOME, gps)
        val snapshot = snapshot()
        assertEquals(Preparation.Unsupported, converter().prepareTrip(snapshot))
        val service = converter(gateway = {
            remoteCalls++
            allowed = false
            it.copy(crs = Crs.GCJ02)
        })
        val grant = CoordinateConsent(identity, CoordinatePurpose.CONVERT) { allowed }
        assertEquals(Preparation.ConsentRequired, service.prepareTrip(snapshot))
        assertEquals(Preparation.ConsentRequired, service.prepareTrip(snapshot, grant.copy(purpose = CoordinatePurpose.PREVIEW)))
        assertEquals(Preparation.ConsentRequired, service.prepareTrip(snapshot, grant.copy(identity = identity.copy(revision = 9))))
        allowed = false
        assertEquals(Preparation.ConsentRequired, service.prepareTrip(snapshot, grant))
        assertEquals(0, remoteCalls)
        allowed = true
        assertEquals(Preparation.Changed, service.prepareTrip(snapshot, grant))
        assertEquals(1, remoteCalls)
        assertEquals(Preparation.ConsentRequired, service.prepareTrip(snapshot, grant))
        assertEquals(1, remoteCalls)
    }

    @Test fun consentAllowsOnlyOneConversionOfARepeatedPoint() {
        store.save(profile, SavedPlaceKind.HOME, gps)
        val snapshot = snapshot()
        val service = converter(gateway = { ++remoteCalls; it.copy(crs = Crs.GCJ02) })
        val grant = CoordinateConsent(identity, CoordinatePurpose.CONVERT) { allowed }
        assertInstanceOf(Preparation.Ready::class.java, service.prepareTrip(snapshot, grant))
        assertEquals(1, remoteCalls)
        allowed = false
        assertEquals(Preparation.ConsentRequired, service.prepareTrip(snapshot, grant))
        assertEquals(1, remoteCalls)
    }

    @Test fun webOrExpiredOrDifferentPlanCannotBeUsedAndOnlyProvenRequirementsCount() {
        store.save(profile, SavedPlaceKind.HOME, gps)
        val base = snapshot()
        val hard = setOf(Routing.AVOID_HIGHWAYS)
        val snapshot = base.copy(trip = base.trip.copy(requirements = hard))
        val service = converter(::convert)
        val ready = assertInstanceOf(Preparation.Ready::class.java, service.prepareTrip(snapshot))
        val sdk = RoutePlan("sdk-1", listOf("r1","r2"), true, 300)
        val chosen = snapshot.copy(plan = sdk, pathId = "r2")
        assertEquals(Preparation.Changed, service.prepareTrip(chosen))
        assertFalse(service.bindSdkPlan(snapshot, ready, sdk.copy(executable = false)))
        assertTrue(service.bindSdkPlan(snapshot, ready, sdk))
        assertEquals(Preparation.UnprovenRequirements, service.prepareTrip(chosen))
        assertTrue(service.bindSdkPlan(snapshot, ready, sdk, mapOf("r2" to hard)))
        assertEquals(Preparation.UnprovenRequirements, service.prepareTrip(chosen.copy(pathId = "r1")))
        assertEquals(Preparation.Changed, service.prepareTrip(chosen.copy(plan = sdk.copy(id = "web", executable = false))))
        assertEquals(Preparation.Changed, service.prepareTrip(chosen.copy(trip = snapshot.trip.copy(stops = snapshot.trip.stops.reversed().mapIndexed { i, s -> s.copy(id = "new$i") }))))
        val next = assertInstanceOf(Preparation.Ready::class.java, service.prepareTrip(chosen))
        assertEquals(hard, next.verified)
        assertEquals(1, localCalls)
        now = 301
        assertEquals(Preparation.Changed, service.prepareTrip(chosen))
    }
}
