package com.autovoice.business.navigation

import com.autovoice.navigation.*
import com.autovoice.business.api.TaskKey
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class NavigationMapPortContractTest {
    private val trip = NavigationTrip(NavigationTarget("目的地", 31.2, 121.5))
    private val request = MapPlanRequest("p1", trip, null, RoutePreference.DEFAULT)
    private val option = MapRoute("42", 1200, 90, null)
    private var now = 1_000L
    private val state = NavigationRouteSession { now }

    private val place = Place("A", "目的地", Point(31.2, 121.5, Crs.GCJ02), evidenceRef = "synthetic")
    private val committed = NavigationOperation(
        TaskKey("i", "task", 3),
        Trip(Purpose.NAVIGATE, listOf(Stop("s", "目的地", listOf(place), "A"))),
        TripEffect.Start("go"), RoutePlan("p1", listOf("42"), true, 2_000), "42", null,
    )

    @Test fun recoveryOfEditedPathRequiresSameTripAndLaterRevisionAndDoesNotRestoreTargets() {
        val start = MapStart("s", request.id, option.id)
        val revised = MapTripIdentity("s", 2, "edited")
        state.restoreStart(start)
        assertFalse(state.started(start, revised.copy(tripId = "another")))
        assertFalse(state.started(start, revised.copy(revision = 1)))
        assertTrue(state.started(start, revised))
        assertNull(state.snapshot.active?.trip)
        assertTrue(state.arrived(revised))
        assertTrue(state.beginPlan(request))
        assertTrue(state.routes(request.id, listOf(option)))
        assertEquals(start, state.reserveStart("s", request.id, option.id))
        assertFalse(state.started(start, revised))
        assertTrue(state.started(start))
        val original = requireNotNull(state.snapshot.active).identity
        assertTrue(state.changeRoute(original, revised.pathId))
        assertFalse(state.changeRoute(revised, original.pathId))
        assertEquals(revised, state.reserveStop("stop"))
        assertEquals(MapNavigationStatus.STOPPING, state.snapshot.active?.navigationStatus)
        assertFalse(state.changeRoute(revised, "late"))
        assertTrue(state.stopFailed("stop", revised))
        assertEquals(MapNavigationStatus.NAVIGATING, state.snapshot.active?.navigationStatus)
        assertTrue(state.arrived(revised))
    }

    @Test fun passageNeedsOrderedCallbacksAndRenumberedSamePathEvidence() {
        val tracker = WaypointProgress(2)
        assertEquals(0, tracker.observe(listOf(0, 1)))
        assertTrue(tracker.verified)
        assertEquals(0, tracker.observe(listOf(0)))
        assertFalse(tracker.verified)
        tracker.arrived(0)
        assertEquals(0, tracker.observe(listOf(1)))
        assertFalse(tracker.verified)
        assertEquals(1, tracker.observe(listOf(0)))
        assertEquals(0, tracker.observe(listOf(0)))
        tracker.arrived(1)
        assertFalse(tracker.verified)
        assertEquals(1, tracker.observe(null))
        assertTrue(tracker.verified)
        val invalid = WaypointProgress(2)
        invalid.observe(listOf(0, 1))
        invalid.arrived(1)
        invalid.observe(emptyList())
        assertFalse(invalid.verified)
    }

    @Test fun passingWaypointsRetiresOldRevisionAndPreservesDestinationAndRouting() {
        val stops = listOf(NavigationTarget("学校", 31.1, 121.2), NavigationTarget("医院", 31.2, 121.3))
        val planned = request.copy(trip = trip.copy(waypoints = stops), preference = RoutePreference.FASTEST,
            requirements = setOf(Routing.AVOID_HIGHWAYS))
        assertTrue(state.beginPlan(planned))
        assertTrue(state.routes(planned.id, listOf(option)))
        assertTrue(state.started(requireNotNull(state.reserveStart("s", planned.id, option.id))))
        val old = requireNotNull(state.snapshot.active).identity
        state.beginSearch("search")
        assertFalse(state.passed(old, 3))
        assertTrue(state.passed(old, 1))
        assertFalse(state.passed(old, 1))
        val next = requireNotNull(state.snapshot.active)
        assertEquals(old.copy(revision = old.revision + 1), next.identity)
        assertEquals(trip.copy(waypoints = stops.drop(1)), next.trip)
        assertEquals(planned.preference, next.preference)
        assertEquals(planned.requirements, next.requirements)
        assertNull(state.snapshot.search)
    }

    @Test fun sameNamedStopsKeepSeparateIdsAcrossReorderPassageAndReroute() {
        val a = NavigationTarget("学校", 31.1, 121.2)
        val b = a.copy(latitude = 31.3)
        val route = trip.copy(waypoints = listOf(a, b))
        assertTrue(state.beginPlan(request.copy(trip = route)))
        assertTrue(state.routes(request.id, listOf(option)))
        assertTrue(state.started(requireNotNull(state.reserveStart("s", request.id, option.id))))
        val start = requireNotNull(state.snapshot.active)
        val (first, second) = start.remainingWaypoints
        assertNotEquals(first.stopId, second.stopId)
        assertTrue(state.changeRoute(start.identity, "edited", route.copy(waypoints = listOf(b, a))))
        val edited = requireNotNull(state.snapshot.active)
        assertEquals(listOf(second, first), edited.remainingWaypoints)
        assertTrue(state.passed(edited.identity, 1))
        assertTrue(state.changeRoute(requireNotNull(state.snapshot.active).identity, "rerouted"))
        val next = requireNotNull(state.snapshot.active)
        assertEquals(listOf(second), next.passedWaypoints)
        assertEquals(listOf(first), next.remainingWaypoints)
        assertEquals(listOf(a), next.trip?.waypoints)
        assertTrue(state.arrived(next.identity))
        assertNull(state.snapshot.active)
    }

    @Test fun noSdkHandsOffOnlyAfterConfirmingTheCompleteOrderedTripOnce() {
        val station = Place("B", "学校", Point(31.1, 121.4, Crs.GCJ02), evidenceRef = "station")
        val offered = decide(TripState.empty(), TripEvent.Offer(Trip(Purpose.NAVIGATE,
            listOf(Stop("via", "学校", listOf(station)), Stop("end", "目的地", listOf(place))))))
        assertEquals(Step.CONFIRM_TRIP, offered.next.step)
        assertTrue(offered.effects.isEmpty())
        val confirmed = decide(offered.next, TripEvent.Confirm("confirmed"))
        assertEquals(TripEffect.Prepare("confirmed"), confirmed.effects.single())
        val prepared = decide(confirmed.next, TripEvent.Prepared("confirmed", valid = true))
        val launch = committed.copy(trip = prepared.next.trip, effect = prepared.effects.single(),
            plan = prepared.next.plan, pathId = prepared.next.pathId)
        val snapshot = TripSnapshot(launch.identity, launch.trip)
        val ready = TripPreparation({ null }, { it == launch.identity }, { null }).prepareTrip(snapshot)
            as Preparation.Ready
        val sent = mutableListOf<NavigationTrip>()
        val effects = NavigationEffects({ id, route, plan, path, valid ->
            assertTrue(valid())
            assertNull(plan)
            assertNull(path)
            sent += route
            NavigationActionResult(id, NavigationActionStatus.HANDED_OFF, "")
        })
        fun rejected(operation: NavigationOperation) {
            assertFalse(effects.dispatch(operation, ready.trip) { true }.accepted)
        }
        rejected(launch.copy(effect = confirmed.effects.single()))
        rejected(launch.copy(effect = TripEffect.Start("sdk-active"), replacing = "sdk-trip"))
        rejected(launch.copy(effect = TripEffect.Start("preference"),
            trip = launch.trip.copy(preferences = setOf(Routing.FASTEST))))
        rejected(launch.copy(effect = TripEffect.Start("wrong-order"),
            trip = launch.trip.copy(stops = launch.trip.stops.reversed())))
        assertTrue(sent.isEmpty())
        assertEquals(NavigationActionStatus.HANDED_OFF, effects.dispatch(launch, ready.trip) { true }.status)
        rejected(launch)
        assertEquals(listOf("学校"), sent.single().waypoints.map { it.name })
        assertEquals("目的地", sent.single().destination.name)
    }

    @Test fun onlyCommittedStartCanConsumeOneAuthorizationEvenAfterAnException() {
        var starts = 0
        val effects = NavigationEffects({ _, _, _, _, _ ->
            starts++
            error("unconfirmed")
        }, { now })
        assertFalse(effects.dispatch("go", TripEffect.Start("go")).accepted)
        assertFalse(effects.dispatch(committed.copy(effect = TripEffect.Prepare("go")), trip) { true }.accepted)
        assertEquals(0, starts)
        assertEquals(NavigationActionStatus.UNKNOWN, effects.dispatch(committed, trip) { true }.status)
        assertFalse(effects.dispatch(committed, trip) { true }.accepted)
        assertEquals(1, starts)
    }

    @Test fun mismatchedPathsWebPlansMissingAuthorizationAndExpiredPlansCannotLaunch() {
        val starts = mutableListOf<String>()
        val rejected = listOf(
            committed.copy(pathId = "43"),
            committed.copy(plan = committed.plan!!.copy(executable = false)),
            committed.copy(plan = committed.plan.copy(expiresAtMs = now)),
            committed.copy(trip = committed.trip.copy(purpose = Purpose.PREVIEW)),
            committed.copy(replacing = "already-driving"),
            committed.copy(plan = null, pathId = null, trip = committed.trip.copy(requirements = setOf(Routing.AVOID_HIGHWAYS))),
        )
        val effects = NavigationEffects({ id, _, plan, path, valid ->
            assertTrue(valid())
            starts += "$id-$plan-$path"
            NavigationActionResult(id, NavigationActionStatus.PENDING, "")
        }, { now })
        rejected.forEachIndexed { index, op ->
            assertFalse(effects.dispatch(op.copy(effect = TripEffect.Start("bad-$index")), trip) { true }.accepted)
        }
        assertFalse(effects.dispatch(committed.copy(effect = TripEffect.Start("stale")), trip) { false }.accepted)
        assertFalse(effects.dispatch(committed.copy(effect = TripEffect.Start("edited")),
            trip.copy(destination = trip.destination.copy(latitude = 33.0))) { true }.accepted)
        assertTrue(starts.isEmpty())
        assertEquals(NavigationActionStatus.PENDING, effects.dispatch(committed, trip) { true }.status)
        assertEquals(listOf("go-p1-42"), starts)
    }

    @Test
    fun `a replacement plan rejects earlier results and old route selection`() {
        assertTrue(state.beginPlan(request))
        assertTrue(state.beginPlan(request.copy(id = "p2")))
        assertFalse(state.routes("p1", listOf(option)))
        assertTrue(state.routes("p2", listOf(option)))
        assertFalse(state.routes("p2", listOf(option.copy(id = "43"))))
        assertNull(state.reserveStart("s1", "p1", "42"))
        assertEquals("42", state.reserveStart("s2", "p2", "42")?.pathId)
        assertNull(state.reserveStart("s3", "p2", "42"))
    }

    @Test
    fun `progress requires a matching confirmed start and gets stale`() {
        start()
        val identity = state.snapshot.active!!.identity
        assertFalse(state.progress(MapProgress(identity.copy(pathId = "99"), 1_000, 100, 10)))
        assertTrue(state.progress(MapProgress(identity, 1_000, 950, 80)))
        assertFalse(state.progress(MapProgress(identity, 999, 1_000, 89)))
        assertFalse(state.progress(MapProgress(identity, 1_000, 1_000, 89)))
        assertEquals(950, state.freshProgress()?.meters)
        now += 30_001
        assertNull(state.freshProgress())
    }

    @Test
    fun `route change retires old observations and cancels old search`() {
        start()
        val original = state.snapshot.active!!.identity
        assertEquals(original, state.beginSearch("search"))
        assertTrue(state.changeRoute(original, "99"))
        assertFalse(state.progress(MapProgress(original, 1_000, 100, 10)))
        assertFalse(state.searchResults("search", original, emptyList()))
        val current = state.snapshot.active!!.identity
        assertEquals("99", current.pathId)
        assertEquals(original.revision + 1, current.revision)
        assertTrue(state.progress(MapProgress(current, 1_000, 100, 10)))
    }

    @Test
    fun `cancelling search retains the active route and discards late results`() {
        start()
        val original = state.snapshot.active!!.identity
        state.beginSearch("search")
        assertTrue(state.cancelSearch(requireNotNull(state.snapshot.search)))
        assertFalse(state.searchResults("search", original, listOf(MapAlongStop(trip.destination))))
        assertEquals(original, state.snapshot.active?.identity)
    }

    @Test
    fun `stop submission and failures never confirm termination`() {
        start()
        val identity = state.snapshot.active!!.identity
        assertEquals(identity, state.reserveStop("stop1"))
        assertNull(state.reserveStop("duplicate"))
        assertTrue(state.stopFailed("stop1", identity))
        assertEquals(identity, state.snapshot.active?.identity)
        assertEquals(identity, state.reserveStop("stop2"))
        assertFalse(state.stopFailed("stop1", identity))
        assertNull(state.freshProgress())
        assertTrue(state.arrived(identity))
        assertFalse(state.arrived(identity))
        assertNull(state.snapshot.active)
    }

    @Test
    fun `failed start retains plan while its late acknowledgement is ignored`() {
        state.beginPlan(request)
        state.routes("p1", listOf(option))
        val first = state.reserveStart("s1", "p1", "42")!!
        assertTrue(state.startFailed(first))
        val second = state.reserveStart("s2", "p1", "42")!!
        assertFalse(state.started(first))
        assertTrue(state.started(second))
        assertEquals("s2", state.snapshot.active?.identity?.tripId)
    }

    @Test
    fun `confirmed stop and close invalidate callbacks`() {
        start()
        val identity = state.snapshot.active!!.identity
        state.reserveStop("stop")
        assertFalse(state.stopped("wrong", identity))
        assertTrue(state.stopped("stop", identity))
        assertTrue(state.beginPlan(request.copy(id = "p2")))
        state.close()
        assertFalse(state.routes("p2", listOf(option)))
        assertFalse(state.beginPlan(request.copy(id = "p3")))
        assertFalse(state.arrived(identity))
    }

    @Test
    fun `unconfirmed stop retains the active trip until matching acknowledgement`() {
        start()
        val identity = state.snapshot.active!!.identity
        state.beginSearch("search")
        state.reserveStop("stop")
        assertTrue(state.cancelSearch(requireNotNull(state.snapshot.search)))
        assertFalse(state.beginPlan(request.copy(id = "another-plan")))
        assertEquals(identity, state.snapshot.active?.identity)
        assertFalse(state.stopped("wrong", identity))
        assertTrue(state.stopped("stop", identity))
        assertNull(state.snapshot.active)
        assertFalse(state.arrived(identity))
        assertTrue(state.beginPlan(request.copy(id = "another-plan")))
    }

    @Test
    fun `timed out plan ignores late success and leaves room to retry`() {
        assertTrue(state.beginPlan(request))
        assertTrue(state.planFailed("p1"))
        assertFalse(state.routes("p1", listOf(option)))
        assertNull(state.snapshot.plan)
        assertTrue(state.beginPlan(request.copy(id = "retry")))
    }

    @Test
    fun `invalid provider measurements are exposed as unknown`() {
        state.beginPlan(request)
        state.routes("p1", listOf(MapRoute("42", -1, -1, Double.NaN)))
        assertEquals(MapRoute("42", null, null, null), state.snapshot.plan?.routes?.single())
        val selection = state.reserveStart("trip", "p1", "42")!!
        state.started(selection)
        val identity = state.snapshot.active!!.identity
        assertTrue(state.progress(MapProgress(identity, now, -1, -1)))
        assertNull(state.freshProgress()?.meters)
        assertNull(state.freshProgress()?.seconds)
    }

    @Test
    fun `read-only estimates cannot be started even with matching route ID`() {
        assertTrue(state.beginPlan(request, selectable = false))
        assertTrue(state.routes("p1", listOf(option)))
        assertNull(state.reserveStart("trip", "p1", "42"))
    }

    @Test
    fun `explicit layer commands keep the requested state when repeated`() {
        assertTrue(MapViewAction.TRAFFIC_ON.targetLayer(MapViewAction.TRAFFIC_ON.targetLayer(false)))
        assertFalse(MapViewAction.TRAFFIC_OFF.targetLayer(MapViewAction.TRAFFIC_OFF.targetLayer(true)))
        assertTrue(MapViewAction.SATELLITE_ON.targetLayer(MapViewAction.SATELLITE_ON.targetLayer(false)))
        assertFalse(MapViewAction.SATELLITE_OFF.targetLayer(MapViewAction.SATELLITE_OFF.targetLayer(true)))
        assertFalse(MapViewAction.SATELLITE.targetLayer(MapViewAction.SATELLITE.targetLayer(false)))
    }

    private fun start() {
        assertTrue(state.beginPlan(request))
        assertTrue(state.routes("p1", listOf(option)))
        val selection = state.reserveStart("trip", "p1", "42")!!
        assertTrue(state.started(selection))
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs = [-1L, 11_999L, 12_000L, 12_001L, 90_000L])
    fun firstPlanChecksElapsedTimeEvenWithoutTimer(elapsed: Long) {
        assertTrue(state.beginPlan(request))
        now += elapsed
        val fresh = elapsed == 11_999L
        assertEquals(fresh, state.routes(request.id, listOf(option)))
        assertEquals(fresh, state.reserveStart("s", request.id, option.id) != null)
        assertFalse(state.routes(request.id, listOf(option)))
    }

    @Test fun expiredPlanCannotInvalidateItsReplacement() {
        state.beginPlan(request)
        now += 12_000L
        assertTrue(state.beginPlan(request.copy(id = "new")))
        assertFalse(state.routes(request.id, listOf(option)))
        assertFalse(state.planFailed(request.id))
        assertTrue(state.routes("new", listOf(option)))
    }
}
