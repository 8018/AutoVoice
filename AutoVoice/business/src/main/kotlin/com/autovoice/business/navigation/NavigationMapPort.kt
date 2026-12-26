package com.autovoice.business.navigation

import com.autovoice.navigation.Routing

enum class RoutePreference(val label: String) {
    DEFAULT("推荐"), FASTEST("时间优先"), LESS_TOLLS("少收费"),
    AVOID_HIGHWAYS("少走高速"), PREFER_HIGHWAYS("高速优先"), AVOID_CONGESTION("躲避拥堵"),
}

data class MapPlanRequest(
    val id: String,
    val trip: NavigationTrip,
    val origin: NavigationTarget?,
    val preference: RoutePreference,
    val destinationIsGps: Boolean = false,
    val requirements: Set<Routing> = emptySet(),
)

data class MapRoute(
    val id: String, val meters: Int?, val seconds: Int?, val tollYuan: Double?,
    /** Only a local provider that verified the actual returned path may supply this evidence. */
    val provenRequirements: Set<Routing> = emptySet(),
)
data class MapStart(val tripId: String, val planId: String, val pathId: String)
data class MapTripIdentity(val tripId: String, val revision: Long, val pathId: String)

sealed interface MapObservation {
    /** Definitive only when this start cannot still complete. */
    data object NotStarted : MapObservation
    /** Provider verified this exact start, including any later route revision in the same trip. */
    data class Active(
        val identity: MapTripIdentity,
        /** Same live provider only. Neither itinerary nor outstanding edit is journaled. */
        val recovered: MapActiveTrip? = null,
        val outstanding: MapEdit? = null,
    ) : MapObservation
    data object Unknown : MapObservation
}

/** Recovery contains opaque IDs only. No places, route geometry, or permission to start. */
data class PendingMapStart(
    val operationId: String,
    val start: MapStart,
    val stopId: String? = null,
    val stopTarget: MapTripIdentity? = null,
)
data class MapProgress(
    val identity: MapTripIdentity, val observedAtMs: Long, val meters: Int?, val seconds: Int?,
    val remainingVerified: Boolean = false,
)

data class MapEdit(val previous: MapTripIdentity, val remaining: NavigationTrip, val request: MapPlanRequest)
data class MapAlongStop(val target: NavigationTarget, val extraMeters: Int? = null, val extraSeconds: Int? = null)
enum class MapAlongCategory(val label: String) {
    TOILET("洗手间"), SERVICE_AREA("服务区"), CHARGING("充电站"), GAS("加油站"), FOOD("餐饮"),
}
enum class MapViewAction {
    ZOOM_IN, ZOOM_OUT, OVERVIEW, TRAFFIC, TRAFFIC_ON, TRAFFIC_OFF, SATELLITE, SATELLITE_ON, SATELLITE_OFF;

    /** Explicit display requests are idempotent. Toggles intentionally reverse the current layer. */
    fun targetLayer(current: Boolean): Boolean = when (this) {
        TRAFFIC_ON, SATELLITE_ON -> true
        TRAFFIC_OFF, SATELLITE_OFF -> false
        TRAFFIC, SATELLITE -> !current
        else -> error("This map action does not target a layer")
    }
}

sealed interface NavigationMapEvent {
    data class Routes(val operationId: String, val values: List<MapRoute>) : NavigationMapEvent
    data class PlanFailed(val operationId: String) : NavigationMapEvent
    data class Started(val request: MapStart) : NavigationMapEvent
    data class StartFailed(val request: MapStart) : NavigationMapEvent
    data class Progress(val value: MapProgress) : NavigationMapEvent
    /** Passage or recalculation has begun, but the next verified route is not available yet. */
    data class RouteUnverified(val identity: MapTripIdentity) : NavigationMapEvent
    data class RouteChanged(val previous: MapTripIdentity, val pathId: String) : NavigationMapEvent
    data class Arrived(val identity: MapTripIdentity) : NavigationMapEvent
    data class WaypointsPassed(val previous: MapTripIdentity, val count: Int) : NavigationMapEvent
    /** The adapter has verified the requested itinerary on consecutive live guidance frames. */
    data class EditApplied(
        val edit: MapEdit, val pathId: String, val observed: MapTripIdentity = edit.previous,
    ) : NavigationMapEvent
    /** Exact request rejected and the remaining itinerary on this revision verified. */
    data class EditFailed(val edit: MapEdit, val observed: MapTripIdentity = edit.previous) : NavigationMapEvent
    data class SearchResults(
        val operationId: String,
        val identity: MapTripIdentity,
        val values: List<MapAlongStop>?,
    ) : NavigationMapEvent
}

/** A one-shot claim for this request. Call after SDK preparation and just before submission. */
fun interface MapAuthorization {
    operator fun invoke(): Boolean
}

/** Calls must be serialized on the provider's owner thread. Boolean returns describe request acceptance. */
interface NavigationMapPort : AutoCloseable {
    fun plan(request: MapPlanRequest): Boolean
    fun previewEdit(edit: MapEdit, done: (MapRoute?) -> Unit): Boolean = false
    /** For both submissions call authorize exactly once after all SDK preparation, immediately
     * before the physical call. Never retain the callback or submit after a refusal. */
    fun commitEdit(edit: MapEdit, authorize: MapAuthorization): Boolean = false
    fun start(request: MapStart, authorize: MapAuthorization): Boolean
    fun reconcile(start: MapStart): MapObservation = MapObservation.Unknown
    fun stop(operationId: String, identity: MapTripIdentity): Boolean
    fun search(operationId: String, identity: MapTripIdentity, category: MapAlongCategory): Boolean
    fun setGuidanceMuted(muted: Boolean): Boolean
    fun setGuidanceVolume(volume: Float): Boolean
    fun applyView(action: MapViewAction): Boolean
}
