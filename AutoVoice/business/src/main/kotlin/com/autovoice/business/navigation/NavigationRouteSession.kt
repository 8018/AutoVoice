package com.autovoice.business.navigation

data class MapPlan(
    val request: MapPlanRequest,
    val routes: List<MapRoute>? = null,
    val selectable: Boolean = true,
    val requestedAtMs: Long,
)
data class MapWaypoint(val stopId: String, val target: NavigationTarget)
enum class MapNavigationStatus { NAVIGATING, STOPPING }

/** Identity-only recovery has no itinerary. Passed stops stay local for this trip's lifetime. */
data class MapActiveTrip(
    val identity: MapTripIdentity, val trip: NavigationTrip?,
    val preference: RoutePreference = RoutePreference.DEFAULT,
    val requirements: Set<com.autovoice.navigation.Routing> = emptySet(),
    val passedWaypoints: List<MapWaypoint> = emptyList(),
    val remainingWaypoints: List<MapWaypoint> = trip?.waypoints.orEmpty().mapIndexed { index, target ->
        MapWaypoint("${identity.tripId}:${identity.revision}:$index", target)
    },
    val navigationStatus: MapNavigationStatus = MapNavigationStatus.NAVIGATING,
) {
    fun passed(count: Int): MapActiveTrip {
        require(count in 1..remainingWaypoints.size)
        val current = requireNotNull(trip)
        return copy(
            identity = identity.copy(revision = identity.revision + 1),
            trip = current.copy(waypoints = current.waypoints.drop(count)),
            passedWaypoints = passedWaypoints + remainingWaypoints.take(count),
            remainingWaypoints = remainingWaypoints.drop(count),
        )
    }

    fun rerouted(next: MapTripIdentity, route: NavigationTrip?): MapActiveTrip {
        val previous = remainingWaypoints.toMutableList()
        val stops = route?.waypoints.orEmpty().mapIndexed { index, target ->
            val match = previous.firstOrNull { it.target === target } ?: previous.firstOrNull { it.target == target }
            if (match != null) previous.remove(match)
            match ?: MapWaypoint("${next.tripId}:${next.revision}:$index", target)
        }
        return copy(identity = next, trip = route, remainingWaypoints = stops)
    }
}
data class MapSearch(
    val operationId: String,
    val identity: MapTripIdentity,
    val results: List<MapAlongStop>? = null,
    val observedAtMs: Long = 0,
)
data class NavigationRouteSnapshot(
    val plan: MapPlan? = null,
    val starting: MapStart? = null,
    val active: MapActiveTrip? = null,
    val progress: MapProgress? = null,
    val stopping: String? = null,
    val search: MapSearch? = null,
)

/**
 * AMap's passage callbacks use original indices, but each progress frame renumbers remaining points
 * from zero. Neither signal alone authorizes dropping a stop. One tracker belongs to one path.
 */
class WaypointProgress(private val total: Int) {
    private var baseline = total == 0
    private var received = 0
    private var projected = 0
    private var invalid = false
    var verified = false
        private set

    fun arrived(index: Int) {
        verified = false
        if (!baseline || index != received || index >= total) invalid = true else received++
    }

    fun observe(remaining: List<Int>?): Int {
        verified = false
        if (invalid) return 0
        val indices = remaining ?: if (received == total) emptyList() else return 0
        if (indices != indices.indices.toList() || indices.size != total - received) return 0
        if (received == 0) baseline = true
        if (!baseline) return 0
        verified = true
        val count = received - projected
        projected = received
        return count
    }
}

/** State changes are serialized by the app. Every asynchronous result checks its original scope. */
class NavigationRouteSession(private val elapsedMs: () -> Long) {
    var snapshot = NavigationRouteSnapshot()
        private set
    private var closed = false
    private val retiredPaths = mutableSetOf<String>()

    fun beginPlan(request: MapPlanRequest, selectable: Boolean = true): Boolean {
        if (closed || snapshot.active != null || snapshot.starting != null || snapshot.plan?.request?.id == request.id) return false
        snapshot = snapshot.copy(plan = MapPlan(
            request.copy(trip = request.trip.copy(waypoints = request.trip.waypoints.toList()),
                requirements = request.requirements.toSet()),
            selectable = selectable,
            requestedAtMs = elapsedMs(),
        ))
        return true
    }

    fun routes(operationId: String, routes: List<MapRoute>): Boolean {
        val plan = pendingPlan(operationId) ?: return false
        if (elapsedMs() - plan.requestedAtMs !in 0L until NavigationTiming.PLAN_TIMEOUT_MS) return false
        if (routes.isEmpty() || routes.map { it.id }.distinct().size != routes.size) return false
        snapshot = snapshot.copy(plan = plan.copy(routes = routes.map { route ->
            route.copy(meters = route.meters?.takeIf { it > 0 }, seconds = route.seconds?.takeIf { it > 0 },
                tollYuan = route.tollYuan?.takeIf { it.isFinite() && it >= 0 })
        }))
        return true
    }

    fun planFailed(operationId: String): Boolean {
        pendingPlan(operationId) ?: return false
        snapshot = snapshot.copy(plan = null)
        return true
    }

    private fun pendingPlan(operationId: String) =
        snapshot.plan?.takeIf { it.request.id == operationId && it.routes == null }

    fun reserveStart(tripId: String, planId: String, pathId: String): MapStart? {
        if (snapshot.starting != null || snapshot.active != null) return null
        val plan = snapshot.plan?.takeIf { it.selectable && it.request.id == planId } ?: return null
        if (plan.routes?.none { it.id == pathId } != false) return null
        return MapStart(tripId, planId, pathId).also { snapshot = snapshot.copy(starting = it) }
    }

    fun restoreStart(request: MapStart) {
        check(!closed && snapshot == NavigationRouteSnapshot())
        snapshot = NavigationRouteSnapshot(starting = request)
    }

    fun started(
        request: MapStart,
        identity: MapTripIdentity = MapTripIdentity(request.tripId, 1, request.pathId),
        recovered: MapActiveTrip? = null,
    ): Boolean {
        val plan = snapshot.plan?.request
        // Only a restored start has no plan. Its provider may already be guiding on a later revision.
        if (snapshot.starting != request || identity.tripId != request.tripId ||
            identity.revision < 1 || identity.pathId.isBlank() ||
            (identity.pathId != request.pathId && (plan != null || identity.revision == 1L))) return false
        if (recovered != null && (plan != null || recovered.identity != identity)) return false
        retiredPaths.clear()
        if (identity.pathId != request.pathId) retiredPaths += request.pathId
        snapshot = snapshot.copy(plan = null, starting = null, active = recovered ?: MapActiveTrip(
            identity, plan?.trip, plan?.preference ?: RoutePreference.DEFAULT, plan?.requirements.orEmpty(),
        ))
        return true
    }

    fun startFailed(request: MapStart): Boolean {
        if (snapshot.starting != request) return false
        snapshot = snapshot.copy(starting = null)
        return true
    }

    fun progress(value: MapProgress): Boolean {
        if (value.identity != snapshot.active?.identity || snapshot.stopping != null ||
            value.observedAtMs <= (snapshot.progress?.observedAtMs ?: Long.MIN_VALUE) ||
            value.observedAtMs > elapsedMs()) return false
        snapshot = snapshot.copy(progress = value.copy(meters = value.meters?.takeIf { it >= 0 },
            seconds = value.seconds?.takeIf { it >= 0 }))
        return true
    }

    fun freshProgress(): MapProgress? =
        snapshot.progress?.takeIf { snapshot.stopping == null && it.isFresh(elapsedMs()) }

    fun invalidateProgress(identity: MapTripIdentity): Boolean {
        if (snapshot.active?.identity != identity || snapshot.stopping != null) return false
        snapshot = snapshot.copy(progress = snapshot.progress?.copy(remainingVerified = false), search = null)
        return true
    }

    fun passed(previous: MapTripIdentity, count: Int): Boolean {
        val active = snapshot.active?.takeIf { it.identity == previous } ?: return false
        val trip = active.trip ?: return false
        if (snapshot.stopping != null || count !in 1..trip.waypoints.size) return false
        snapshot = snapshot.copy(
            active = active.passed(count),
            progress = null, search = null,
        )
        return true
    }

    fun changeRoute(previous: MapTripIdentity, pathId: String, trip: NavigationTrip? = snapshot.active?.trip): Boolean {
        val active = snapshot.active?.takeIf { it.identity == previous } ?: return false
        if (snapshot.stopping != null || pathId == previous.pathId || pathId.isBlank() || pathId in retiredPaths) return false
        retiredPaths += previous.pathId
        snapshot = snapshot.copy(
            active = active.rerouted(previous.copy(revision = previous.revision + 1, pathId = pathId), trip),
            progress = null, search = null,
        )
        return true
    }

    fun reserveStop(operationId: String): MapTripIdentity? {
        val active = snapshot.active ?: return null
        if (snapshot.stopping != null) return null
        snapshot = snapshot.copy(stopping = operationId, active = active.copy(navigationStatus = MapNavigationStatus.STOPPING))
        return active.identity
    }

    fun stopFailed(operationId: String, identity: MapTripIdentity): Boolean {
        if (snapshot.stopping != operationId || snapshot.active?.identity != identity) return false
        snapshot = snapshot.copy(stopping = null, active = snapshot.active?.copy(navigationStatus = MapNavigationStatus.NAVIGATING))
        return true
    }

    fun stopped(operationId: String, identity: MapTripIdentity): Boolean {
        if (snapshot.stopping != operationId) return false
        return arrived(identity)
    }

    fun arrived(identity: MapTripIdentity): Boolean {
        if (snapshot.active?.identity != identity) return false
        snapshot = snapshot.copy(active = null, progress = null, stopping = null, search = null)
        return true
    }

    fun beginSearch(operationId: String): MapTripIdentity? {
        val identity = snapshot.active?.identity ?: return null
        if (snapshot.stopping != null) return null
        snapshot = snapshot.copy(search = MapSearch(operationId, identity, observedAtMs = elapsedMs()))
        return identity
    }

    fun searchResults(operationId: String, identity: MapTripIdentity, values: List<MapAlongStop>): Boolean {
        val now = elapsedMs()
        val search = snapshot.currentSearch(now)?.takeIf { it.pending(operationId, identity) } ?: return false
        snapshot = snapshot.copy(search = search.copy(results = values.toList(), observedAtMs = now))
        return true
    }

    fun expireSearch(expected: MapSearch): Boolean =
        snapshot.search === expected && !expected.isFresh(elapsedMs()) && cancelSearch(expected)

    fun cancelSearch(expected: MapSearch): Boolean {
        val current = snapshot.search ?: return false
        if (current.operationId != expected.operationId || current.identity != expected.identity) return false
        snapshot = snapshot.copy(search = null)
        return true
    }

    fun close() {
        closed = true
        snapshot = NavigationRouteSnapshot()
    }
}
