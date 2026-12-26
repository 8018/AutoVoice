package com.autovoice.app.navigation

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import com.amap.api.maps.AMap
import com.amap.api.maps.CoordinateConverter
import com.amap.api.maps.model.LatLng
import com.amap.api.navi.AMapNavi
import com.amap.api.navi.AMapNaviIndependentRouteListener
import com.amap.api.navi.AMapNaviListener
import com.amap.api.navi.AMapNaviView
import com.amap.api.navi.AMapNaviViewOptions
import com.amap.api.navi.enums.NaviType
import com.amap.api.navi.enums.PathPlanningStrategy
import com.amap.api.navi.enums.TransportType
import com.amap.api.navi.model.*
import com.amap.api.services.core.AMapException
import com.amap.api.services.core.LatLonPoint
import com.amap.api.services.routepoisearch.RoutePOISearch
import com.amap.api.services.routepoisearch.RoutePOISearch.RoutePOISearchType
import com.amap.api.services.routepoisearch.RoutePOISearchQuery
import com.autovoice.business.navigation.*
import java.lang.ref.WeakReference

@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
internal class AmapNavigationMap(
    private val context: Context,
    private val navi: AMapNavi,
    private val onEvent: (NavigationMapEvent) -> Unit,
) : AndroidNavigationMap, AMapNaviListener {
    private val handler = Handler(Looper.getMainLooper())
    private val audio = AmapGuidanceAudio(context)
    private var closed = false
    private var available = true
    private var planId: String? = null
    private var group: AMapNaviPathGroup? = null
    @Volatile private var starting: MapStart? = null
    private var confirmed: MapStart? = null
    @Volatile private var active: MapTripIdentity? = null
    private val retiredPaths = mutableSetOf<String>()
    private var currentObservation: Observation? = null
    private var recalculatingSince: Long? = null
    private var view: AMapNaviView? = null
    private var viewResumed = false
    private var viewLoaded = false
    private var normalMapType: Int? = null
    private var stopping = false
    private var plannedTrip: NavigationTrip? = null
    private var remaining: NavigationTrip? = null
    private var guidingTrip: NavigationTrip? = null
    private var recovered: MapActiveTrip? = null
    private var passages: WaypointProgress? = null
    @Volatile private var submission: Submission? = null

    private class Submission(val edit: MapEdit, val timestamp: Long) {
        @Volatile var requestId = -1
        var candidatePath: String? = null
        var rejected = false
    }

    init {
        navi.setUseInnerVoice(false)
        navi.addAMapNaviListener(this)
    }

    override fun plan(request: MapPlanRequest): Boolean {
        if (closed || !available || active != null || starting != null) return false
        group = null
        planId = request.id
        plannedTrip = request.trip
        val origin = request.origin?.let { poi(it, gps = true) }
        if (request.origin != null && origin == null) return false
        val destination = poi(request.trip.destination, request.destinationIsGps) ?: return false
        val waypoints = request.trip.waypoints.map { poi(it) ?: return false }
        return navi.independentCalculateRoute(origin, destination, waypoints, strategy(request.preference),
            TransportType.Drive, object : AMapNaviIndependentRouteListener {
                override fun onIndependentCalculateSuccess(value: AMapNaviPathGroup?) = dispatch {
                    if (planId != request.id || group != null || starting != null || active != null) return@dispatch
                    val routes = value?.let { paths ->
                        (0 until paths.pathCount).mapNotNull { index ->
                            paths.getPath(index)?.takeIf { it.pathid > 0 }?.let { path ->
                                MapRoute(path.pathid.toString(), path.allLength.takeIf { it > 0 },
                                    path.allTime.takeIf { it > 0 }, path.tollCost.takeIf { it >= 0 }?.toDouble())
                            }
                        }.distinctBy { it.id }
                    }.orEmpty()
                    if (routes.isEmpty()) {
                        planId = null
                        onEvent(NavigationMapEvent.PlanFailed(request.id))
                    } else {
                        group = value
                        onEvent(NavigationMapEvent.Routes(request.id, routes))
                    }
                }

                override fun onIndependentCalculateFail(result: AMapCalcRouteResult?) = dispatch {
                    if (planId != request.id || group != null) return@dispatch
                    planId = null
                    onEvent(NavigationMapEvent.PlanFailed(request.id))
                }

                override fun onIndependentCalculateInvoke(requestId: Int) = Unit
            })
    }

    private fun matches(path: AMapNaviPath?, trip: NavigationTrip): Boolean {
        if (path == null || path.endPoi?.name != trip.destination.name ||
            path.endPoi?.coordinate != LatLng(trip.destination.latitude, trip.destination.longitude)) return false
        val actual = path.wayPoint.orEmpty()
        return actual.size == trip.waypoints.size && actual.zip(trip.waypoints).all { (point, expected) ->
            kotlin.math.abs(point.latitude - expected.latitude) <= 0.000001 &&
                kotlin.math.abs(point.longitude - expected.longitude) <= 0.000001
        }
    }

    private fun canEdit(edit: MapEdit): Boolean {
        val observation = currentObservation ?: return false
        // This SDK exposes no proof of mandatory routing constraints on the applied path.
        return !closed && available && !stopping && recalculatingSince == null && active == edit.previous && submission == null &&
            remaining == edit.remaining && passages?.verified == true && edit.request.requirements.isEmpty() &&
            observation.pathId == edit.previous.pathId && SystemClock.elapsedRealtime() - observation.timestamp in 0..30_000 &&
            AMapNavi.isNaviStarted() && navi.naviPath?.pathid?.toString() == edit.previous.pathId &&
            guidingTrip?.let { matches(navi.naviPath, it) } == true
    }

    override fun previewEdit(edit: MapEdit, done: (MapRoute?) -> Unit): Boolean {
        if (!canEdit(edit)) return false
        val request = edit.request
        val origin = request.origin?.let { poi(it, gps = true) } ?: return false
        val destination = poi(request.trip.destination) ?: return false
        val waypoints = request.trip.waypoints.map { poi(it) ?: return false }
        return navi.independentCalculateRoute(origin, destination, waypoints, strategy(request.preference),
            TransportType.Drive, object : AMapNaviIndependentRouteListener {
                override fun onIndependentCalculateSuccess(value: AMapNaviPathGroup?) = dispatch {
                    val path = value?.mainPath?.takeIf { it.pathid > 0 && matches(it, request.trip) }
                    done(if (path == null || !canEdit(edit)) null else MapRoute(
                        path.pathid.toString(), path.allLength, path.allTime, path.tollCost.toDouble(),
                    ))
                }
                override fun onIndependentCalculateFail(result: AMapCalcRouteResult?) = dispatch { done(null) }
                override fun onIndependentCalculateInvoke(requestId: Int) = Unit
            })
    }

    override fun commitEdit(edit: MapEdit, authorize: MapAuthorization): Boolean {
        if (!canEdit(edit)) return false
        val request = edit.request
        val origin = request.origin?.let { poi(it, gps = true) } ?: return false
        val destination = poi(request.trip.destination) ?: return false
        val waypoints = request.trip.waypoints.map { poi(it) ?: return false }
        // Waypoint names alone are not observable on the live path.
        if (matches(navi.naviPath, request.trip)) return false
        val strategy = strategy(request.preference)
        if (!canEdit(edit)) return false
        val pending = Submission(edit, SystemClock.elapsedRealtime())
        if (!authorize() || closed || !available || stopping || active != edit.previous ||
            submission != null || recalculatingSince != null || passages?.verified != true) return false
        submission = pending
        val accepted = navi.calculateDriveRoute(origin, destination, waypoints, strategy) { id ->
            pending.requestId = id
        }
        if (!accepted) submission = null
        return accepted
    }

    override fun start(request: MapStart, authorize: MapAuthorization): Boolean {
        if (closed || !available || planId != request.planId || active != null || starting != null) return false
        val paths = group ?: return false
        val index = (0 until paths.pathCount).firstOrNull { paths.getPath(it)?.pathid?.toString() == request.pathId }
            ?: return false
        if (paths.mainPathIndex != index && !paths.selectRouteWithIndex(index)) return false
        if (paths.mainPath?.pathid?.toString() != request.pathId) return false
        if (!authorize() || closed || !available || group !== paths || planId != request.planId ||
            active != null || starting != null) return false
        starting = request
        if (navi.startNaviWithPath(NaviType.GPS, paths)) return true
        starting = null
        return false
    }

    override fun reconcile(start: MapStart): MapObservation {
        if (closed) return MapObservation.Unknown
        // Only the very same in-process SDK instance can vouch for the saved request.
        // A new process with a coincidentally matching path must remain unknown.
        detached?.takeIf { it.sdk.get() === navi && it.start == start }?.let {
            active = it.active
            recovered = it.trip
            plannedTrip = it.plannedTrip
            guidingTrip = it.guidingTrip
            remaining = it.trip?.trip
            passages = it.passages
            submission = it.submission
            retiredPaths.addAll(it.retiredPaths)
            stopping = it.stopping
            if (active == null) starting = start else confirmed = start
            detached = null
        }
        val running = AMapNavi.isNaviStarted()
        if (starting == start && running && navi.naviPath?.pathid?.toString() == start.pathId) {
            confirmStart(start)
        }
        if (confirmed != start) return MapObservation.Unknown
        val identity = active ?: return MapObservation.Unknown
        if (!running && stopping) {
            active = null
            confirmed = null
            stopping = false
            submission = null
            remaining = null
            passages = null
            currentObservation = null
            return MapObservation.NotStarted
        }
        return if (running && navi.naviPath?.pathid?.toString() == identity.pathId)
            MapObservation.Active(identity, recovered?.takeIf { it.identity == identity }, submission?.edit)
        else MapObservation.Unknown
    }

    override fun stop(operationId: String, identity: MapTripIdentity): Boolean {
        if (closed || active != identity || stopping) return false
        if (!AMapNavi.isNaviStarted() || navi.naviPath?.pathid?.toString() != identity.pathId) return false
        navi.stopNavi()
        audio.stop()
        stopping = true
        submission = null
        return true
    }

    override fun search(operationId: String, identity: MapTripIdentity, category: MapAlongCategory): Boolean {
        if (closed || stopping || active != identity) return false
        val observation = currentObservation?.takeIf {
            it.pathId == identity.pathId && SystemClock.elapsedRealtime() - it.timestamp in 0..30_000
        } ?: return false
        val path = navi.naviPath?.takeIf { it.pathid.toString() == identity.pathId } ?: return false
        val remainder = remainingPolyline(path, observation) ?: return false
        val query = RoutePOISearchQuery(remainder, category.searchType(), 500)
        val search = RoutePOISearch(context, query)
        search.setPoiSearchListener { result, code ->
            dispatch {
                if (active != identity || stopping) return@dispatch
                val stops = if (code == AMapException.CODE_AMAP_SUCCESS && result != null) {
                    result.routePois.orEmpty().mapNotNull { item ->
                        val point = item.point ?: return@mapNotNull null
                        val name = item.title?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        runCatching { MapAlongStop(NavigationTarget(name, point.latitude, point.longitude)) }.getOrNull()
                    }.take(5)
                } else null
                onEvent(NavigationMapEvent.SearchResults(operationId, identity, stops))
            }
        }
        search.searchRoutePOIAsyn()
        return true
    }

    private fun remainingPolyline(path: AMapNaviPath, observation: Observation): List<LatLonPoint>? {
        val steps = path.steps ?: return null
        val step = steps.getOrNull(observation.step) ?: return null
        val links = step.links ?: return null
        val coordinates = links.getOrNull(observation.link)?.coords ?: return null
        if (observation.point !in coordinates.indices) return null
        val remaining = coordinates.drop(observation.point) +
            links.drop(observation.link + 1).flatMap { it.coords.orEmpty() } +
            steps.drop(observation.step + 1).flatMap { it.coords.orEmpty() }
        return remaining.map { LatLonPoint(it.latitude, it.longitude) }.distinctAdjacent().takeIf { it.size >= 2 }
    }

    private fun List<LatLonPoint>.distinctAdjacent(): List<LatLonPoint> = filterIndexed { i, point ->
        i == 0 || point.latitude != this[i - 1].latitude || point.longitude != this[i - 1].longitude
    }

    override fun setGuidanceMuted(muted: Boolean) = active != null && !stopping && audio.mute(muted)

    override fun setGuidanceVolume(volume: Float) = active != null && !stopping && audio.volume(volume)

    override fun createView(context: Context): View? {
        if (closed || view != null) return null
        val options = AMapNaviViewOptions().apply {
            setLayoutVisible(true)
            setAutoChangeZoom(false)
            setBroadcastModeEnabled(false)
        }
        return AMapNaviView(context, options).also { current ->
            current.onCreate(null)
            current.setOnMapLoadedListener {
                if (view === current) {
                    normalMapType = current.map.mapType
                    viewLoaded = true
                }
            }
            view = current
        }
    }

    override fun resumeView(view: View) {
        val current = this.view ?: return
        if (view === current && !viewResumed) {
            current.onResume()
            viewResumed = true
        }
    }

    override fun pauseView(view: View) {
        val current = this.view ?: return
        if (view === current && viewResumed) {
            current.onPause()
            viewResumed = false
        }
    }

    override fun releaseView(view: View) {
        val current = this.view ?: return
        if (view !== current) return
        pauseView(current)
        this.view = null
        viewLoaded = false
        normalMapType = null
        current.onDestroy()
    }

    override fun applyView(action: MapViewAction): Boolean {
        if (!viewLoaded || !viewResumed || active == null || stopping) return false
        val current = view ?: return false
        val map = current.map ?: return false
        when (action) {
            MapViewAction.ZOOM_IN -> {
                if (map.cameraPosition.zoom >= map.maxZoomLevel) return false
                current.zoomIn()
            }
            MapViewAction.ZOOM_OUT -> {
                if (map.cameraPosition.zoom <= map.minZoomLevel) return false
                current.zoomOut()
            }
            MapViewAction.OVERVIEW -> current.displayOverview()
            MapViewAction.TRAFFIC, MapViewAction.TRAFFIC_ON, MapViewAction.TRAFFIC_OFF -> {
                val requested = action.targetLayer(map.isTrafficEnabled)
                map.isTrafficEnabled = requested
                return map.isTrafficEnabled == requested
            }
            MapViewAction.SATELLITE, MapViewAction.SATELLITE_ON, MapViewAction.SATELLITE_OFF -> {
                val enabled = action.targetLayer(map.mapType == AMap.MAP_TYPE_SATELLITE)
                val requested = if (enabled) AMap.MAP_TYPE_SATELLITE else normalMapType ?: AMap.MAP_TYPE_NAVI
                map.mapType = requested
                return map.mapType == requested
            }
        }
        return true
    }

    override fun detachForRecovery() = detachForRecovery(null)

    override fun detachForRecovery(active: MapActiveTrip?) {
        if (closed) return
        (starting ?: confirmed)?.let {
            val trip = active?.takeIf { value -> value.identity == this.active && value.trip == remaining } ?: recovered
            detached = Detached(WeakReference(navi), it, this.active, stopping, retiredPaths.toSet(),
                trip, plannedTrip, guidingTrip, passages, submission?.apply { candidatePath = null })
        }
        release(destroy = false)
    }

    override fun close() = release(destroy = true)

    private fun release(destroy: Boolean) {
        if (closed) return
        closed = true
        handler.removeCallbacksAndMessages(null)
        view?.let { runCatching { releaseView(it) } }
        navi.removeAMapNaviListener(this)
        if (destroy && !stopping && (starting != null || active != null)) navi.stopNavi()
        audio.close()
        group = null
        if (destroy) AMapNavi.destroy()
    }

    private data class Detached(
        val sdk: WeakReference<AMapNavi>, val start: MapStart, val active: MapTripIdentity?, val stopping: Boolean,
        val retiredPaths: Set<String>,
        val trip: MapActiveTrip?, val plannedTrip: NavigationTrip?, val guidingTrip: NavigationTrip?,
        val passages: WaypointProgress?, val submission: Submission?,
    )

    private companion object {
        var detached: Detached? = null
    }

    override fun onInitNaviFailure() = dispatch {
        available = false
        starting?.let { onEvent(NavigationMapEvent.StartFailed(it)) }
        if (starting == null && group == null) planId?.let { onEvent(NavigationMapEvent.PlanFailed(it)) }
        starting = null
        planId = null
    }

    override fun onInitNaviSuccess() = Unit

    override fun onStartNavi(type: Int) {
        val request = starting ?: return
        dispatch {
            if (type != NaviType.GPS || navi.naviPath?.pathid?.toString() != request.pathId) return@dispatch
            confirmStart(request)
        }
    }

    private fun confirmStart(request: MapStart) {
        if (starting != request) return
        confirmed = request
        active = MapTripIdentity(request.tripId, 1, request.pathId)
        starting = null
        planId = null
        currentObservation = null
        retiredPaths.clear()
        recalculatingSince = null
        submission = null
        remaining = plannedTrip
        guidingTrip = remaining
        recovered = null
        passages = remaining?.takeIf { matches(navi.naviPath, it) }?.let { WaypointProgress(it.waypoints.size) }
        stopping = false
        onEvent(NavigationMapEvent.Started(request))
    }

    override fun onNaviInfoUpdate(info: NaviInfo?) {
        if (info == null || info.pathId <= 0) return
        val tripId = starting?.tripId ?: active?.tripId ?: return
        val via = info.toViaInfo?.map { it.viaIndex }
        val observation = Observation(
            info.pathId.toString(), SystemClock.elapsedRealtime(), info.curStep, info.curLink, info.curPoint,
            info.pathRetainDistance.takeIf { it >= 0 }, info.pathRetainTime.takeIf { it >= 0 },
        )
        dispatch {
            if (tripId != (starting?.tripId ?: active?.tripId)) return@dispatch
            val actualPath = navi.naviPath?.pathid?.toString()
            if (observation.pathId != actualPath || stopping) return@dispatch
            // Some versions report the path only on the first identity-bearing progress callback.
            starting?.takeIf { it.pathId == actualPath && AMapNavi.isNaviStarted() }?.let(::confirmStart)
            val current = active ?: return@dispatch
            if (observation.timestamp <= (currentObservation?.timestamp ?: Long.MIN_VALUE)) return@dispatch
            if (observation.timestamp <= (recalculatingSince ?: Long.MIN_VALUE)) return@dispatch
            recalculatingSince = null
            val pending = submission
            if (pending != null && observation.timestamp < pending.timestamp) return@dispatch
            if (observation.pathId != current.pathId) {
                if (observation.pathId in retiredPaths) return@dispatch
                val candidate = pending?.takeIf {
                    !it.rejected && current.tripId == it.edit.previous.tripId && passages?.verified == true &&
                        AMapNavi.isNaviStarted() &&
                        matches(navi.naviPath, it.edit.request.trip)
                }
                if (candidate != null) {
                    val targets = candidate.edit.request.trip
                    val evidence = WaypointProgress(targets.waypoints.size)
                    evidence.observe(via)
                    if (!evidence.verified || observation.meters == null || observation.seconds == null) {
                        candidate.candidatePath = null
                        return@dispatch
                    }
                    // Calculation callbacks alone do not prove guidance switched to the new itinerary.
                    if (candidate.candidatePath != observation.pathId) {
                        candidate.candidatePath = observation.pathId
                        currentObservation = observation
                        return@dispatch
                    }
                    remaining = targets
                    submission = null
                }
                retiredPaths += current.pathId
                active = current.copy(revision = current.revision + 1, pathId = observation.pathId)
                recovered = recovered?.rerouted(checkNotNull(active), remaining)
                guidingTrip = remaining
                passages = remaining?.takeIf { matches(navi.naviPath, it) }?.let { WaypointProgress(it.waypoints.size) }
                if (candidate != null) onEvent(NavigationMapEvent.EditApplied(candidate.edit, observation.pathId, current))
                else onEvent(NavigationMapEvent.RouteChanged(current, observation.pathId))
            } else {
                pending?.candidatePath = null
            }
            val count = passages?.observe(via) ?: 0
            if (count > 0) {
                val previous = checkNotNull(active)
                recovered = recovered?.passed(count)
                remaining = remaining?.let { it.copy(waypoints = it.waypoints.drop(count)) }
                active = previous.copy(revision = previous.revision + 1)
                onEvent(NavigationMapEvent.WaypointsPassed(previous, count))
            }
            currentObservation = observation
            onEvent(NavigationMapEvent.Progress(MapProgress(
                checkNotNull(active), observation.timestamp, observation.meters, observation.seconds,
                remainingVerified = passages?.verified == true && guidingTrip?.let { matches(navi.naviPath, it) } == true,
            )))
            resolveRejection()
        }
    }

    override fun onArriveDestination() = dispatchForActiveRoute { current ->
        if (navi.naviPath?.pathid?.toString() != current.pathId) return@dispatchForActiveRoute
        active = null
        confirmed = null
        submission = null
        remaining = null
        passages = null
        currentObservation = null
        audio.stop()
        stopping = false
        onEvent(NavigationMapEvent.Arrived(current))
    }

    override fun onGetNavigationText(type: Int, text: String?) = dispatch {
        if (active != null && !stopping && text != null) audio.speak(text)
    }

    // AMap emits both overloads on some engines. Use only the typed callback.
    override fun onGetNavigationText(text: String?) = Unit

    override fun convertGps(point: NavigationTarget): NavigationTarget? {
        if (closed || !available || point.coordinateSystem != NavigationCoordinateSystem.WGS84) return null
        val coordinate = CoordinateConverter(context).from(CoordinateConverter.CoordType.GPS)
            .coord(LatLng(point.latitude, point.longitude)).convert() ?: return null
        return NavigationTarget(point.name, coordinate.latitude, coordinate.longitude, NavigationCoordinateSystem.GCJ02)
    }

    private fun poi(target: NavigationTarget, gps: Boolean = false): NaviPoi? {
        val point = if (gps) convertGps(target.copy(coordinateSystem = NavigationCoordinateSystem.WGS84)) ?: return null
            else target
        return NaviPoi(target.name, LatLng(point.latitude, point.longitude), null)
    }

    private fun dispatch(action: () -> Unit) {
        handler.post { if (!closed) action() }
    }

    private fun dispatchForActiveRoute(action: (MapTripIdentity) -> Unit) {
        val identity = active ?: return
        dispatch {
            // Earlier passage frames can advance the revision without changing the guiding path.
            val current = active ?: return@dispatch
            if (current.tripId == identity.tripId && current.pathId == identity.pathId) action(current)
        }
    }

    private fun strategy(preference: RoutePreference): Int = when (preference) {
        RoutePreference.DEFAULT -> PathPlanningStrategy.DRIVING_MULTIPLE_ROUTES_DEFAULT
        RoutePreference.FASTEST -> PathPlanningStrategy.DRIVING_MULTIPLE_SHORTEST_TIME_DISTANCE
        RoutePreference.LESS_TOLLS -> PathPlanningStrategy.DRIVING_MULTIPLE_ROUTES_AVOID_COST
        RoutePreference.AVOID_HIGHWAYS -> PathPlanningStrategy.DRIVING_MULTIPLE_ROUTES_AVOID_HIGHSPEED
        RoutePreference.PREFER_HIGHWAYS -> PathPlanningStrategy.DRIVING_MULTIPLE_ROUTES_PRIORITY_HIGHSPEED
        RoutePreference.AVOID_CONGESTION -> PathPlanningStrategy.DRIVING_MULTIPLE_ROUTES_AVOID_CONGESTION
    }

    private fun MapAlongCategory.searchType(): RoutePOISearchType = when (this) {
        MapAlongCategory.TOILET -> RoutePOISearchType.TypeToilet
        MapAlongCategory.SERVICE_AREA -> RoutePOISearchType.TypeServiceArea
        MapAlongCategory.CHARGING -> RoutePOISearchType.TypeChargeStation
        MapAlongCategory.GAS -> RoutePOISearchType.TypeGasStation
        MapAlongCategory.FOOD -> RoutePOISearchType.TypeFood
    }

    private data class Observation(
        val pathId: String, val timestamp: Long, val step: Int, val link: Int, val point: Int,
        val meters: Int?, val seconds: Int?,
    )

    override fun onTrafficStatusUpdate() = Unit
    override fun onLocationChange(location: AMapNaviLocation?) = Unit
    override fun onEndEmulatorNavi() = Unit
    override fun onCalculateRouteFailure(code: Int) = Unit
    override fun onReCalculateRouteForYaw() = recalculating()
    override fun onReCalculateRouteForTrafficJam() = recalculating()

    private fun recalculating() = dispatchForActiveRoute { identity ->
        if (!stopping) {
            recalculatingSince = SystemClock.elapsedRealtime()
            submission?.candidatePath = null
            onEvent(NavigationMapEvent.RouteUnverified(identity))
        }
    }

    override fun onArrivedWayPoint(index: Int) = dispatchForActiveRoute { identity ->
        if (stopping) return@dispatchForActiveRoute
        if (navi.naviPath?.pathid?.toString() != identity.pathId) {
            // An unscoped passage during a path switch cannot authorize the submitted itinerary.
            passages = null
        } else {
            passages?.arrived(index)
        }
        onEvent(NavigationMapEvent.RouteUnverified(identity))
    }
    override fun onGpsOpenStatus(open: Boolean) = Unit
    override fun updateCameraInfo(info: Array<out AMapNaviCameraInfo>?) = Unit
    override fun updateIntervalCameraInfo(start: AMapNaviCameraInfo?, end: AMapNaviCameraInfo?, type: Int) = Unit
    override fun onServiceAreaUpdate(info: Array<out AMapServiceAreaInfo>?) = Unit
    override fun showCross(cross: AMapNaviCross?) = Unit
    override fun hideCross() = Unit
    override fun showModeCross(cross: AMapModelCross?) = Unit
    override fun hideModeCross() = Unit
    override fun showLaneInfo(info: Array<out AMapLaneInfo>?, background: ByteArray?, front: ByteArray?) = Unit
    override fun showLaneInfo(info: AMapLaneInfo?) = Unit
    override fun hideLaneInfo() = Unit
    override fun onCalculateRouteSuccess(routeIds: IntArray?) = Unit
    override fun notifyParallelRoad(type: Int) = Unit
    override fun OnUpdateTrafficFacility(info: Array<out AMapNaviTrafficFacilityInfo>?) = Unit
    override fun OnUpdateTrafficFacility(info: AMapNaviTrafficFacilityInfo?) = Unit
    override fun updateAimlessModeStatistics(info: AimLessModeStat?) = Unit
    override fun updateAimlessModeCongestionInfo(info: AimLessModeCongestionInfo?) = Unit
    override fun onPlayRing(type: Int) = Unit
    override fun onCalculateRouteSuccess(result: AMapCalcRouteResult?) = Unit
    override fun onCalculateRouteFailure(result: AMapCalcRouteResult?) {
        val pending = submission ?: return
        val requestId = result?.routeRequestId ?: return
        dispatch {
            if (submission !== pending || requestId <= 0 || requestId != pending.requestId || stopping) return@dispatch
            pending.rejected = true
            resolveRejection()
        }
    }

    private fun resolveRejection() {
        val pending = submission?.takeIf { it.rejected } ?: return
        val identity = active ?: return
        val observation = currentObservation ?: return
        // A frame captured before the request cannot establish what is still guiding after rejection.
        if (observation.timestamp <= pending.timestamp) return
        if (stopping || recalculatingSince != null || identity.tripId != pending.edit.previous.tripId || !AMapNavi.isNaviStarted() ||
            observation.pathId != identity.pathId || SystemClock.elapsedRealtime() - observation.timestamp !in 0..30_000 ||
            navi.naviPath?.pathid?.toString() != identity.pathId ||
            passages?.verified != true || guidingTrip?.let { matches(navi.naviPath, it) } != true) return
        submission = null
        onEvent(NavigationMapEvent.EditFailed(pending.edit, identity))
    }
    override fun onNaviRouteNotify(data: AMapNaviRouteNotifyData?) = Unit
    override fun onGpsSignalWeak(weak: Boolean) = Unit
}
