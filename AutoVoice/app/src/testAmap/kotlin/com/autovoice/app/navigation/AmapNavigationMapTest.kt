package com.autovoice.app.navigation

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import com.amap.api.maps.CoordinateConverter
import com.amap.api.maps.model.LatLng
import com.amap.api.navi.AMapCalculateRouteListener
import com.amap.api.navi.AMapNavi
import com.amap.api.navi.AMapNaviIndependentRouteListener
import com.amap.api.navi.enums.NaviType
import com.amap.api.navi.model.*
import com.amap.api.services.core.AMapException
import com.amap.api.services.core.LatLonPoint
import com.amap.api.services.routepoisearch.*
import com.autovoice.business.navigation.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*

/** Actual SDK types and adapter. Only SDK I/O, main loop and time are simulated. */
@Suppress("DEPRECATION")
class AmapNavigationMapTest {
    private val resources = mutableListOf<AutoCloseable>()
    private val events = mutableListOf<NavigationMapEvent>()
    private val home = NavigationTarget("家", 31.0, 121.0)
    private val store = NavigationTarget("超市", 31.1, 121.1)
    private val station = NavigationTarget("加油站", 31.2, 121.2)
    private val original = NavigationTrip(home, listOf(store))
    private val plan = MapPlanRequest("plan", original, null, RoutePreference.DEFAULT)
    private val start = MapStart("trip", plan.id, "10")
    private val identity = MapTripIdentity("trip", 1, "10")
    private val changed = original.copy(waypoints = listOf(station, store))
    private val edit = MapEdit(identity, original, plan.copy(id = "edit", trip = changed,
        origin = NavigationTarget("当前位置", 31.3, 121.3, NavigationCoordinateSystem.WGS84)))
    private val context = mock(Context::class.java)
    private val sdk = mock(AMapNavi::class.java)
    private lateinit var map: AmapNavigationMap
    private lateinit var calculation: AMapNaviIndependentRouteListener
    private var running = true
    private var now = 100L

    @BeforeEach fun setup() {
        resources += mockStatic(AMapNavi::class.java).apply {
            `when`<Boolean> { AMapNavi.isNaviStarted() }.thenAnswer { running }
        }
        resources += mockStatic(SystemClock::class.java).apply {
            `when`<Long> { SystemClock.elapsedRealtime() }.thenAnswer { now }
        }
        resources += mockConstruction(Handler::class.java) { handler, _ ->
            `when`(handler.post(any())).thenAnswer { it.getArgument<Runnable>(0).run(); true }
        }
        resources += mockConstruction(CoordinateConverter::class.java) { converter, _ ->
            `when`(converter.from(any())).thenReturn(converter)
            `when`(converter.coord(any())).thenReturn(converter)
            `when`(converter.convert()).thenReturn(LatLng(31.31, 121.31))
        }
        `when`(sdk.independentCalculateRoute(any(), any(), anyList(), anyInt(), anyInt(), any())).thenAnswer {
            calculation = it.getArgument(5)
            true
        }
        `when`(sdk.startNaviWithPath(eq(NaviType.GPS), any())).thenReturn(true)
        `when`(sdk.calculateDriveRoute(any(), any(), anyList(), anyInt(), any())).thenAnswer {
            it.getArgument<AMapCalculateRouteListener>(4).onCalculateInvoke(46)
            true
        }
        map = AmapNavigationMap(context, sdk, events::add)
    }

    @AfterEach fun cleanup() {
        try {
            if (::map.isInitialized) map.close()
        } finally {
            resources.asReversed().forEach { it.close() }
        }
    }

    private fun path(id: Long, trip: NavigationTrip) = mock(AMapNaviPath::class.java).apply {
        `when`(pathid).thenReturn(id)
        `when`(allLength).thenReturn(4200)
        `when`(allTime).thenReturn(600)
        val end = trip.destination
        `when`(endPoi).thenReturn(NaviPoi(end.name, LatLng(end.latitude, end.longitude), null))
        `when`(wayPoint).thenReturn(trip.waypoints.map { NaviLatLng(it.latitude, it.longitude) })
    }

    private fun group(path: AMapNaviPath) = mock(AMapNaviPathGroup::class.java).apply {
        `when`(pathCount).thenReturn(1)
        `when`(getPath(0)).thenReturn(path)
        `when`(mainPath).thenReturn(path)
    }

    private fun progress(id: Long, count: Int) {
        now++
        val via = Array(count) { index ->
            mock(AMapNaviToViaInfo::class.java).apply { `when`(viaIndex).thenReturn(index) }
        }
        val info = mock(NaviInfo::class.java).apply {
            `when`(pathId).thenReturn(id)
            `when`(toViaInfo).thenReturn(via)
            `when`(pathRetainDistance).thenReturn(3000)
            `when`(pathRetainTime).thenReturn(400)
        }
        map.onNaviInfoUpdate(info)
    }

    private fun begin() {
        val path = path(10, original)
        `when`(sdk.naviPath).thenReturn(path)
        assertTrue(map.plan(plan))
        calculation.onIndependentCalculateSuccess(group(path))
        assertEquals(NavigationMapEvent.Routes("plan", listOf(MapRoute("10", 4200, 600, 0.0))), events.single())
        assertFalse(map.start(start.copy(pathId = "11")) { true })
        assertTrue(map.start(start) { true })
        map.onStartNavi(NaviType.GPS)
        assertEquals(NavigationMapEvent.Started(start), events.last())
        progress(10, 1)
        assertTrue((events.last() as NavigationMapEvent.Progress).value.remainingVerified)
        events.clear()
    }

    @Test fun selectingPathCanConsumeTheLastMillisecondOfAuthorization() {
        val paths = group(path(10, original))
        `when`(paths.mainPathIndex).thenReturn(1)
        `when`(paths.selectRouteWithIndex(0)).thenAnswer { now++; true }
        assertTrue(map.plan(plan))
        calculation.onIndependentCalculateSuccess(paths)
        val deadline = now + 1
        assertFalse(map.start(start) { now < deadline })
        verify(paths).selectRouteWithIndex(0)
        verify(sdk, never()).startNaviWithPath(anyInt(), any())
        assertTrue(map.start(start) { true })
    }

    @Test fun lostEditAuthorizationDoesNotReachSdkOrLeaveAnOutstandingEdit() {
        begin()
        assertFalse(map.commitEdit(edit) { false })
        verify(sdk, never()).calculateDriveRoute(any(), any(), anyList(), anyInt(), any())
        assertTrue(map.commitEdit(edit) { true })
    }

    @Test fun previewAndSubmissionRequireMatchingItineraryAndTwoLiveFrames() {
        begin()
        val results = mutableListOf<MapRoute?>()
        assertTrue(map.previewEdit(edit, results::add))
        calculation.onIndependentCalculateSuccess(group(path(11, changed.copy(waypoints = listOf(store, station)))))
        assertEquals(listOf<MapRoute?>(null), results)
        assertTrue(map.previewEdit(edit, results::add))
        calculation.onIndependentCalculateSuccess(group(path(12, changed)))
        assertEquals(MapRoute("12", 4200, 600, 0.0), results.last())
        assertFalse(map.commitEdit(edit.copy(request = edit.request.copy(trip = original))) { true })
        assertTrue(map.commitEdit(edit) { true })
        assertFalse(map.commitEdit(edit) { true })
        val applied = path(13, changed)
        `when`(sdk.naviPath).thenReturn(applied)
        progress(13, 2)
        assertTrue(events.isEmpty())
        progress(13, 2)
        assertEquals(NavigationMapEvent.EditApplied(edit, "13"), events.first())
        assertEquals(identity.copy(revision = 2, pathId = "13"), (events.last() as NavigationMapEvent.Progress).value.identity)
    }

    @Test fun rejectionNeedsProgressAfterSubmissionBeforeRestoringTheDraft() {
        begin()
        now += 10
        assertTrue(map.commitEdit(edit) { true })
        val failure = mock(AMapCalcRouteResult::class.java)
        `when`(failure.routeRequestId).thenReturn(46)
        map.onCalculateRouteFailure(failure)
        assertTrue(events.isEmpty())
        assertFalse(map.commitEdit(edit) { true })
        progress(10, 1)
        assertEquals(NavigationMapEvent.EditFailed(edit), events.last())
        map.onCalculateRouteFailure(failure)
        assertEquals(1, events.filterIsInstance<NavigationMapEvent.EditFailed>().size)
    }

    @Test fun staleFailureCannotRejectAnotherRequestAndYawRequiresFreshEvidence() {
        begin()
        assertTrue(map.commitEdit(edit) { true })
        val failure = mock(AMapCalcRouteResult::class.java)
        `when`(failure.routeRequestId).thenReturn(45, 46)
        map.onCalculateRouteFailure(failure)
        assertTrue(events.isEmpty())
        map.onReCalculateRouteForYaw()
        map.onCalculateRouteFailure(failure)
        assertEquals(NavigationMapEvent.RouteUnverified(identity), events.single())
        progress(10, 1)
        assertEquals(NavigationMapEvent.EditFailed(edit), events.last())
        now += 30_001
        assertFalse(map.commitEdit(edit) { true })
    }

    @Test fun passageAndRecoveryRetainVerifiedRemainingTripOnlyOnSameSdk() {
        begin()
        map.onArrivedWayPoint(0)
        assertEquals(NavigationMapEvent.RouteUnverified(identity), events.single())
        assertFalse(map.commitEdit(edit) { true })
        progress(10, 0)
        assertTrue(events.contains(NavigationMapEvent.WaypointsPassed(identity, 1)))
        val active = MapActiveTrip(identity, original).passed(1)
        map.detachForRecovery(active)
        assertEquals(MapObservation.Unknown, map.reconcile(start))
        val other = AmapNavigationMap(context, mock(AMapNavi::class.java), events::add)
        assertEquals(MapObservation.Unknown, other.reconcile(start))
        other.detachForRecovery()
        map = AmapNavigationMap(context, sdk, events::add)
        assertEquals(MapObservation.Active(active.identity, active), map.reconcile(start))
        assertFalse(map.stop("stop", identity))
        assertTrue(map.stop("stop", active.identity))
        assertFalse(map.stop("stop", active.identity))
        running = false
        assertEquals(MapObservation.NotStarted, map.reconcile(start))
    }

    @Test fun alongRouteQueryUsesRemainingCoordinatesAndIgnoresResultsAfterArrival() {
        begin()
        lateinit var query: RoutePOISearchQuery
        lateinit var callback: RoutePOISearch.OnRoutePOISearchListener
        resources += mockConstruction(RoutePOISearch::class.java) { search, construction ->
            query = construction.arguments()[1] as RoutePOISearchQuery
            doAnswer { invocation ->
                callback = invocation.getArgument(0)
                null
            }.`when`(search).setPoiSearchListener(any())
        }
        val a = NaviLatLng(31.0, 121.0)
        val b = NaviLatLng(31.1, 121.1)
        val c = NaviLatLng(31.2, 121.2)
        val first = AMapNaviStep().apply {
            links = listOf(AMapNaviLink().apply { coords = listOf(a, b) })
        }
        val second = AMapNaviStep().apply { coords = listOf(b, c) }
        val current = sdk.naviPath
        `when`(current.steps).thenReturn(listOf(first, second))
        assertTrue(map.search("query", identity, MapAlongCategory.GAS))
        assertEquals(RoutePOISearch.RoutePOISearchType.TypeGasStation, query.searchType)
        assertEquals(listOf(31.0, 31.1, 31.2), query.polylines.map { it.latitude })
        val found = RoutePOIItem().apply {
            title = station.name
            point = LatLonPoint(station.latitude, station.longitude)
        }
        val response = RoutePOISearchResult(arrayListOf(RoutePOIItem(), found), query)
        callback.onRoutePoiSearched(response, AMapException.CODE_AMAP_SUCCESS)
        assertEquals(NavigationMapEvent.SearchResults("query", identity, listOf(MapAlongStop(station))), events.single())
        map.onArriveDestination()
        callback.onRoutePoiSearched(response, AMapException.CODE_AMAP_SUCCESS)
        assertEquals(NavigationMapEvent.Arrived(identity), events.last())
        assertEquals(MapObservation.Unknown, map.reconcile(start))
    }

    @Test fun independentPlanFailuresAreScopedToCurrentCalculation() {
        assertTrue(map.plan(plan))
        val obsolete = calculation
        assertTrue(map.plan(plan.copy(id = "new")))
        obsolete.onIndependentCalculateSuccess(group(path(10, original)))
        obsolete.onIndependentCalculateFail(null)
        assertTrue(events.isEmpty())
        calculation.onIndependentCalculateSuccess(group(path(0, original)))
        assertEquals(NavigationMapEvent.PlanFailed("new"), events.single())
        assertTrue(map.plan(plan))
        calculation.onIndependentCalculateFail(null)
        assertEquals(NavigationMapEvent.PlanFailed(plan.id), events.last())
        map.onInitNaviFailure()
        assertFalse(map.plan(plan))
    }

    @Test fun trafficRerouteCannotReusePreviewOrReturnToRetiredPath() {
        begin()
        val results = mutableListOf<MapRoute?>()
        assertTrue(map.previewEdit(edit, results::add))
        map.onReCalculateRouteForTrafficJam()
        calculation.onIndependentCalculateSuccess(group(path(11, changed)))
        assertNull(results.single())
        val old = sdk.naviPath
        val replacement = path(12, original)
        `when`(sdk.naviPath).thenReturn(replacement)
        progress(12, 1)
        assertTrue(events.contains(NavigationMapEvent.RouteChanged(identity, "12")))
        assertFalse(map.commitEdit(edit) { true })
        events.clear()
        `when`(sdk.naviPath).thenReturn(old)
        progress(10, 1)
        assertTrue(events.isEmpty())
    }
}
