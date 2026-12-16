package com.autovoice.app.navigation

import android.content.Context
import android.view.View
import com.autovoice.voicebusiness.navigation.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class NavigationRuntimeTest {
    private class Dispatcher : NavigationDispatcher {
        var now = 0L
        val timers = mutableMapOf<Runnable, Long>()
        override fun elapsedMs() = now
        override fun isMainThread() = true
        override fun post(task: Runnable) = task.run()
        override fun postDelayed(task: Runnable, delayMs: Long) { timers[task] = now + delayMs }
        override fun removeCallbacks(task: Runnable) { timers.remove(task) }
        override fun clear() = timers.clear()
        fun advance(ms: Long) {
            now += ms
            timers.filterValues { it <= now }.keys.forEach { timers.remove(it); it.run() }
        }
    }

    private open class MapAdapter(val emit: (NavigationMapEvent) -> Unit) : AndroidNavigationMap {
        lateinit var plan: MapPlanRequest
        lateinit var start: MapStart
        var stopped: MapTripIdentity? = null
        var closed = false
        var starts = 0
        val stops = mutableListOf<MapTripIdentity>()
        var observed: MapObservation = MapObservation.Unknown
        override fun reconcile(start: MapStart) = observed
        override fun plan(request: MapPlanRequest): Boolean { plan = request; return true }
        override fun start(request: MapStart): Boolean { starts++; start = request; return true }
        override fun stop(operationId: String, identity: MapTripIdentity): Boolean {
            stops += identity
            stopped = identity
            return true
        }
        override fun search(operationId: String, identity: MapTripIdentity, category: MapAlongCategory) = true
        override fun setGuidanceMuted(muted: Boolean) = true
        override fun setGuidanceVolume(volume: Float) = true
        override fun applyView(action: MapViewAction) = true
        override fun createView(context: Context): View? = null
        override fun resumeView(view: View) = Unit
        override fun pauseView(view: View) = Unit
        override fun releaseView(view: View) = Unit
        override fun detachForRecovery() = Unit
        override fun close() { closed = true }
        fun routes() = emit(NavigationMapEvent.Routes(plan.id, listOf(MapRoute("path", 1200, 130, null))))
    }

    /** A second provider confirms inline, before returning from the physical start call. */
    private class InlineMap(emit: (NavigationMapEvent) -> Unit) : MapAdapter(emit) {
        override fun start(request: MapStart): Boolean {
            super.start(request)
            emit(NavigationMapEvent.Started(request))
            return true
        }

        override fun convertGps(point: NavigationTarget) =
            point.copy(latitude = point.latitude + 0.01, coordinateSystem = NavigationCoordinateSystem.GCJ02)
    }

    private val main = Dispatcher()
    private val trip = NavigationTrip(NavigationTarget("车站", 31.1, 121.1))
    private var location: NavigationTarget? = NavigationTarget("起点", 31.2, 121.2)
    private var refreshes = 0
    private var state = NavigationRuntimeUi()
    private lateinit var map: MapAdapter
    private val samples = mutableListOf<NavigationOperationSample>()
    private val runtime = NavigationRuntime(
        main, { true }, { MapAdapter(it).also { adapter -> map = adapter } }, "key",
        { location }, { refreshes++ }, { state = it }, { { samples.add(it) } },
    )

    private val journal = object : MapStartJournal {
        var saved: PendingMapStart? = null
        var writable = true
        override fun read() = saved
        override fun write(value: PendingMapStart?): Boolean {
            if (!writable) return false
            saved = value
            return true
        }
    }
    private val uris = mutableListOf<String>()
    private fun newRuntime(factory: ((NavigationMapEvent) -> Unit) -> MapAdapter = ::MapAdapter) =
        NavigationRuntime(
            main, { true }, { factory(it).also { adapter -> map = adapter } }, "key",
            { location }, { refreshes++ }, { state = it }, { { samples.add(it) } }, journal,
        ).apply { enableUnifiedNavigation { uris.add(it) }; enableEmbedded() }

    @Test fun externalStopCannotReplaceStartingOrClosedTrip() {
        val current = newRuntime()
        launch(current)
        assertEquals("请在地图内确认并结束导航", current.stopExternalFromVoice())
        current.close()
        assertEquals("请在地图内确认并结束导航", current.stopExternalFromVoice())
    }

    @Test fun lateAndRepeatedReceiptsDoNotInflateLaunchMetrics() {
        val current = newRuntime()
        val start = launch(current)
        repeat(2) { map.emit(NavigationMapEvent.Started(start)) }
        assertFalse(current.dispatchStart("one", trip, "plan-one", "path") { true }.accepted)
        assertEquals(listOf("trip_authorization","sdk_submit"), samples.map { it.operation.name.lowercase() }
            .filter { it == "trip_authorization" || it.endsWith("_submit") })
        assertEquals(NavigationOutcome.SUCCEEDED, samples.single { it.operation.name == "SDK_SUBMIT" }.outcome)
    }

    private fun launch(current: NavigationRuntime, id: String = "one"): MapStart {
        var delivered = 0
        current.planTrip(MapPlanRequest("plan-$id", trip, null, RoutePreference.DEFAULT)) {
            assertEquals("path", it?.single()?.id)
            delivered++
        }
        map.routes()
        map.routes()
        assertEquals(1, delivered)
        assertEquals(0, map.starts)
        assertEquals(NavigationActionStatus.PENDING, current.dispatchStart(id, trip, "plan-$id", "path") { true }.status)
        assertEquals(1, map.starts)
        assertNull(state.snapshot.active)
        return map.start
    }

    @Test fun timeoutStopRebuildAndDuplicateStartedStopOnlyTheOriginal() {
        val first = newRuntime()
        val start = launch(first)
        main.advance(12_000)
        assertEquals(NavigationActionStatus.UNKNOWN, state.lastStart?.status)
        first.stopTrip(requireNotNull(first.activeTrip()))
        first.stopFromVoice()
        assertTrue(map.stops.isEmpty())
        first.leaveTracking()
        assertEquals(start, state.snapshot.starting)
        assertFalse(first.dispatchStart("two", trip, null, null) { true }.accepted)
        assertEquals(1, map.starts)
        first.close()
        assertFalse(map.closed, "An unresolved SDK must not be destroyed as if it had stopped")
        val restored = newRuntime()
        assertEquals(start, state.snapshot.starting)
        assertEquals(0, map.starts)
        assertFalse(restored.dispatchStart("three", trip, null, null) { true }.accepted)
        map.emit(NavigationMapEvent.Started(start.copy(tripId = "other")))
        map.emit(NavigationMapEvent.Started(start.copy(planId = "other")))
        map.emit(NavigationMapEvent.Started(start.copy(pathId = "other")))
        assertTrue(map.stops.isEmpty())
        repeat(2) { map.emit(NavigationMapEvent.Started(start)) }
        val actual = MapTripIdentity(start.tripId, 1, "path")
        assertEquals(listOf(actual), map.stops)
        assertEquals(actual, state.snapshot.active?.identity)
        assertEquals(NavigationActionStatus.STARTED, state.lastStart?.status)
        restored.close()
        newRuntime()
        map.emit(NavigationMapEvent.Started(start))
        assertTrue(map.stops.isEmpty())
        assertTrue(uris.isEmpty())
    }

    @Test fun exactStartFailureCancelsDeferredStopAndIgnoresLaterSuccess() {
        val current = newRuntime()
        val start = launch(current)
        current.stopFromVoice()
        map.emit(NavigationMapEvent.StartFailed(start.copy(pathId = "foreign")))
        assertEquals(start, state.snapshot.starting)
        map.emit(NavigationMapEvent.StartFailed(start))
        map.emit(NavigationMapEvent.Started(start))
        assertEquals(NavigationActionStatus.FAILED, state.lastStart?.status)
        assertTrue(map.stops.isEmpty())
        assertNull(current.activeTrip())
        assertNull(journal.read())
    }

    @Test fun onlyAnExactReconciliationCanResolveUncertaintyAndStop() {
        val current = newRuntime()
        val start = launch(current)
        map.observed = MapObservation.Active(MapTripIdentity("foreign", 1, "path"))
        main.advance(12_000)
        current.requestStop()
        assertEquals(start, state.snapshot.starting)
        assertTrue(map.stops.isEmpty())
        val actual = MapTripIdentity(start.tripId, 1, start.pathId)
        map.observed = MapObservation.Active(actual)
        current.reconcile()
        current.reconcile()
        assertEquals(listOf(actual), map.stops)
        map.emit(NavigationMapEvent.Arrived(actual.copy(revision = 2)))
        assertNotNull(current.activeTrip())
        map.observed = MapObservation.NotStarted
        current.reconcile()
        assertNull(current.activeTrip())
        assertNull(journal.read())
    }

    @Test fun uriIsAHandoffOnlyAndFailureCannotRetryTheSameOperation() {
        runtime.enableUnifiedNavigation { uris.add(it); uris.size == 1 }
        assertEquals(NavigationActionStatus.HANDED_OFF, runtime.dispatchStart("a", trip, null, null) { true }.status)
        assertEquals(NavigationOutcome.HANDED_OFF, samples.single { it.operation.name == "URI_SUBMIT" }.outcome)
        assertNull(runtime.activeTrip())
        assertNull(state.snapshot.active)
        assertFalse(runtime.dispatchStart("a", trip, null, null) { true }.accepted)
        assertEquals(NavigationActionStatus.FAILED, runtime.dispatchStart("b", trip, null, null) { true }.status)
        assertFalse(runtime.dispatchStart("b", trip, null, null) { true }.accepted)
        assertEquals(2, uris.size)
        assertTrue(uris.first().startsWith("androidamap://navi?"))
        assertFalse(runtime.dispatchStart("web", trip, "web", "path") { true }.accepted)
        assertEquals(2, uris.size)
    }

    @Test fun bothProvidersRequireBoundPlanAndIgnoreDuplicatesAndStopsForAnOldRevision() {
        for (factory in listOf(::MapAdapter, ::InlineMap)) {
            val current = newRuntime(factory)
            val request = MapPlanRequest("sdk", trip, null, RoutePreference.DEFAULT)
            current.planTrip(request) { assertEquals("path", it?.single()?.id) }
            map.routes()
            current.start("sdk", "path")
            assertFalse(current.handleTrip(trip))
            assertFalse(current.dispatchStart("web", trip, "web", "path") { true }.accepted)
            assertFalse(current.dispatchStart("stale", trip, "sdk", "path") { false }.accepted)
            assertFalse(current.dispatchStart("edited", trip.copy(destination = trip.destination.copy(name = "别处")),
                "sdk", "path") { true }.accepted)
            assertEquals(0, map.starts)
            val result = current.dispatchStart("go", trip, "sdk", "path") { true }
            if (map is InlineMap) assertEquals(NavigationActionStatus.STARTED, result.status)
            else assertEquals(NavigationActionStatus.PENDING, result.status)
            map.emit(NavigationMapEvent.Started(map.start))
            main.advance(12_000)
            assertEquals(NavigationActionStatus.STARTED, state.lastStart?.status)
            val original = requireNotNull(current.activeTrip())
            val identity = requireNotNull(state.snapshot.active?.identity)
            map.emit(NavigationMapEvent.RouteChanged(identity, "next"))
            current.stopTrip(original)
            assertTrue(map.stops.isEmpty())
            current.requestStop()
            current.requestStop()
            val newIdentity = MapTripIdentity(identity.tripId, 2, "next")
            assertEquals(listOf(newIdentity), map.stops)
            map.emit(NavigationMapEvent.Arrived(newIdentity))
            assertFalse(current.dispatchStart("go", trip, "sdk", "path") { true }.accepted)
            assertEquals(1, map.starts)
            current.close()
        }
        assertTrue(uris.isEmpty())
    }

    @Test fun failedRecoveryWritePreventsPhysicalLaunch() {
        val current = newRuntime()
        current.planTrip(MapPlanRequest("sdk", trip, null, RoutePreference.DEFAULT)) { }
        map.routes()
        journal.writable = false
        assertFalse(current.dispatchStart("go", trip, "sdk", "path") { true }.accepted)
        assertEquals(0, map.starts)
        assertTrue(uris.isEmpty())
    }

    @Test fun localConversionUsesOnlyAvailableGpsConverter() {
        val point = trip.destination.copy(coordinateSystem = NavigationCoordinateSystem.WGS84)
        assertNull(runtime.convertGps(point))
        val current = newRuntime(::InlineMap)
        val converted = requireNotNull(current.convertGps(point))
        assertEquals(31.11, converted.latitude, 0.0001)
        assertEquals(NavigationCoordinateSystem.GCJ02, converted.coordinateSystem)
        assertNull(current.convertGps(converted))
    }

    @Test fun uncertainStartRecoveredBeforeSdkSetupAlsoBlocksUriAndAnOldOperationCannotReplay() {
        val first = newRuntime()
        val start = launch(first)
        first.close()
        val recovered = NavigationRuntime(
            main, { true }, { MapAdapter(it).also { adapter -> map = adapter } }, "key",
            { location }, { }, { state = it }, { null }, journal,
        )
        recovered.enableUnifiedNavigation { uris.add(it) }
        assertFalse(recovered.dispatchStart("different", trip, null, null) { true }.accepted)
        recovered.enableEmbedded()
        map.observed = MapObservation.NotStarted
        recovered.reconcile()
        assertNull(recovered.activeTrip())
        map.emit(NavigationMapEvent.Started(start))
        assertNull(recovered.activeTrip())
        recovered.planTrip(MapPlanRequest("retry", trip, null, RoutePreference.DEFAULT)) { }
        map.routes()
        assertFalse(recovered.dispatchStart("one", trip, "retry", "path") { true }.accepted)
        assertEquals(0, map.starts)
        assertTrue(uris.isEmpty())
    }

    @Test fun previewDoesNotLaunchGuidanceOrAcceptStaleRouteChoice() {
        runtime.enableEmbedded()
        runtime.previewTrip(trip)
        map.routes()
        assertFalse(requireNotNull(state.snapshot.plan).selectable)
        assertNull(state.snapshot.starting)
        runtime.resolveVoiceCommand("少收费")!!.invoke()
        assertEquals(RoutePreference.LESS_TOLLS, map.plan.preference)
        map.routes()
        runtime.prepareStart(map.plan.id)
        map.routes()
        assertNull(state.snapshot.starting)
        val choose = requireNotNull(runtime.resolveVoiceCommand("选择第一条路线"))
        runtime.dismissPlan(map.plan.id)
        choose()
        assertNull(state.snapshot.starting)
    }

    @Test fun voiceStopRetiresActiveMapAndIgnoresLateCallbacks() {
        runtime.enableEmbedded()
        assertTrue(runtime.handleTrip(trip))
        val old = map
        old.routes()
        old.emit(NavigationMapEvent.Started(old.start))
        val active = requireNotNull(state.snapshot.active)
        assertTrue(state.showMap)
        assertEquals("已发送结束导航请求", runtime.stopFromVoice())
        assertEquals(active.identity, old.stopped)
        assertTrue(old.closed)
        assertNotSame(old, map)
        assertFalse(state.showMap)
        assertNull(state.snapshot.active)
        old.emit(NavigationMapEvent.Started(old.start))
        main.advance(60_000)
        assertNull(state.snapshot.active)
        assertEquals(listOf(NavigationOutcome.SUCCEEDED, NavigationOutcome.SUCCEEDED, NavigationOutcome.ACCEPTED),
            samples.map { it.outcome })
    }

    @Test fun cancelWhilePlanningDoesNotStartOnLateRoutes() {
        runtime.enableEmbedded()
        runtime.handleTrip(trip)
        main.advance(150)
        assertEquals("已取消路线规划", runtime.stopFromVoice())
        map.routes()
        main.advance(60_000)
        assertNull(state.snapshot.plan)
        assertNull(state.snapshot.starting)
        assertEquals(NavigationOutcome.CANCELLED, samples.single().outcome)
        assertEquals(150L, samples.single().durationMs)
    }

    @Test fun timeoutAndMissingPositionAreDistinctAndCloseClearsTimers() {
        runtime.enableEmbedded()
        val origin = location
        location = null
        runtime.handleTrip(trip)
        assertEquals(1, refreshes)
        assertEquals(NavigationOutcome.MISSING_LOCATION, samples.single().outcome)
        location = origin
        runtime.handleTrip(trip)
        main.advance(12_000)
        assertEquals(NavigationOutcome.TIMEOUT, samples.last().outcome)
        assertNull(state.snapshot.plan)
        runtime.handleTrip(trip)
        runtime.close()
        assertTrue(main.timers.isEmpty())
        assertTrue(map.closed)
        assertEquals(NavigationOutcome.UNKNOWN, samples.last().outcome)
        assertFalse(runtime.handleTrip(trip))
    }
}
