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

    private class MapAdapter(val emit: (NavigationMapEvent) -> Unit) : AndroidNavigationMap {
        lateinit var plan: MapPlanRequest
        lateinit var start: MapStart
        var stopped: MapTripIdentity? = null
        var closed = false
        override fun plan(request: MapPlanRequest): Boolean { plan = request; return true }
        override fun start(request: MapStart): Boolean { start = request; return true }
        override fun stop(operationId: String, identity: MapTripIdentity): Boolean {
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
        override fun close() { closed = true }
        fun routes() = emit(NavigationMapEvent.Routes(plan.id, listOf(MapRoute("path", 1200, 130, null))))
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
