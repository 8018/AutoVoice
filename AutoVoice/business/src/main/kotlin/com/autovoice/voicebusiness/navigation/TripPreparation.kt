package com.autovoice.voicebusiness.navigation

import com.autovoice.navigation.Crs
import com.autovoice.navigation.Place
import com.autovoice.navigation.Point
import com.autovoice.navigation.RoutePlan
import com.autovoice.navigation.Routing
import com.autovoice.navigation.Trip
import com.autovoice.voicebusiness.dialog.TaskIdentity

data class TripSnapshot(
    val identity: TaskIdentity,
    val trip: Trip,
    val plan: RoutePlan? = null,
    val pathId: String? = null,
    val replacing: String? = null,
) {
    override fun toString() = "TripSnapshot(revision=${identity.revision}, stops=${trip.stops.size})"

    internal fun sameRoute(other: TripSnapshot): Boolean =
        identity.taskId == other.identity.taskId && identity.interactionId == other.identity.interactionId &&
            replacing == other.replacing && trip.copy(purpose = other.trip.purpose) == other.trip
}

enum class CoordinatePurpose { CONVERT, PREVIEW }

/** A local, revocable grant to the connected gateway for exactly one task revision and one purpose. */
data class CoordinateConsent(
    val identity: TaskIdentity, val purpose: CoordinatePurpose, val granted: () -> Boolean,
) {
    fun permits(snapshot: TripSnapshot, use: CoordinatePurpose): Boolean =
        snapshot.identity == identity && purpose == use && granted()
}

sealed interface Preparation {
    class Ready internal constructor(
        internal val snapshot: TripSnapshot, val trip: NavigationTrip, val verified: Set<Routing>,
    ) : Preparation
    data object ConsentRequired : Preparation
    data object Changed : Preparation
    data object Unsupported : Preparation
    data object UnprovenRequirements : Preparation
}

/** Owned by one device navigation session. All calls run on the map's owner thread. */
class TripPreparation(
    private val saved: (String) -> Place?,
    private val current: (TaskIdentity) -> Boolean,
    private val local: (NavigationTarget) -> NavigationTarget?,
    private val gateway: ((Point) -> Point?)? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class SdkBinding(
        val snapshot: TripSnapshot, val plan: RoutePlan, val ready: Preparation.Ready,
        val verification: Map<String, Set<Routing>>,
    )
    private var sdk: SdkBinding? = null
    private var previous: TripSnapshot? = null
    private val converted = mutableMapOf<Point, Point>()

    fun clear() {
        converted.clear()
        previous = null
        sdk = null
    }

    fun valid(snapshot: TripSnapshot): Boolean = current(snapshot.identity) &&
        snapshot.trip.ready && snapshot.trip.stops.all { stop ->
            val place = stop.selected ?: return@all false
            place.savedVersion == null || saved(place.id) == place
        }

    /** Called only by the local SDK response adapter. A wire plan cannot create a binding. */
    fun bindSdkPlan(
        snapshot: TripSnapshot, ready: Preparation.Ready, plan: RoutePlan,
        proven: Map<String, Set<Routing>> = emptyMap(),
    ): Boolean {
        if (!valid(snapshot) || ready.snapshot != snapshot || !plan.executable || plan.expiresAtMs <= now() ||
            proven.keys.any { it !in plan.paths }) return false
        sdk = SdkBinding(snapshot, plan.copy(paths = plan.paths.toList()), ready, proven.mapValues { it.value.toSet() })
        return true
    }

    fun prepareTrip(snapshot: TripSnapshot, consent: CoordinateConsent? = null): Preparation {
        if (!valid(snapshot)) return Preparation.Changed
        if (snapshot.plan != null) {
            val bound = sdk ?: return Preparation.Changed
            if (!snapshot.sameRoute(bound.snapshot) || snapshot.plan != bound.plan ||
                snapshot.pathId !in bound.plan.paths || now() >= bound.plan.expiresAtMs) return Preparation.Changed
            val verified = bound.verification[snapshot.pathId].orEmpty()
            if (!verified.containsAll(snapshot.trip.requirements)) return Preparation.UnprovenRequirements
            return Preparation.Ready(snapshot, bound.ready.trip, verified)
        }
        if (snapshot.pathId != null) return Preparation.Changed
        if (previous?.sameRoute(snapshot) != true) clear()
        previous = snapshot

        val gatewayPoints = mutableMapOf<Point, Point>()
        val points = mutableListOf<NavigationTarget>()
        for (stop in snapshot.trip.stops) {
            val place = stop.selected ?: return Preparation.Changed
            val source = place.point
            var point = if (source.crs == Crs.GCJ02) source else converted[source]
            if (point == null) {
                if (!valid(snapshot)) return Preparation.Changed
                val target = local(NavigationTarget(place.name, source.lat, source.lon, NavigationCoordinateSystem.WGS84))
                if (!valid(snapshot)) return Preparation.Changed
                if (target != null) {
                    if (target.coordinateSystem != NavigationCoordinateSystem.GCJ02) return Preparation.Unsupported
                    point = Point(target.latitude, target.longitude, Crs.GCJ02)
                    converted[source] = point
                } else {
                    val send = gateway ?: return Preparation.Unsupported
                    if (consent?.permits(snapshot, CoordinatePurpose.CONVERT) != true) return Preparation.ConsentRequired
                    if (!valid(snapshot)) return Preparation.Changed
                    point = gatewayPoints[source] ?: send(source)
                    if (!valid(snapshot) || !consent.permits(snapshot, CoordinatePurpose.CONVERT)) return Preparation.Changed
                    if (point?.crs != Crs.GCJ02) return Preparation.Unsupported
                    gatewayPoints[source] = point
                }
            }
            points += NavigationTarget(place.name, point.lat, point.lon)
        }
        if (!valid(snapshot)) return Preparation.Changed
        return Preparation.Ready(snapshot, NavigationTrip(points.last(), points.dropLast(1)), emptySet())
    }
}
