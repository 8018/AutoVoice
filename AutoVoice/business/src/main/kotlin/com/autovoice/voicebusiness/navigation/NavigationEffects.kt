package com.autovoice.voicebusiness.navigation

import com.autovoice.navigation.Crs
import com.autovoice.navigation.Purpose
import com.autovoice.navigation.TripEffect

/** One instance per task owner. Only the coordinator's committed Start registers a launch. */
class NavigationEffects(
    private val start: (String, NavigationTrip, String?, String?, () -> Boolean) -> NavigationActionResult,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private class Launch(
        val operation: NavigationOperation,
        val trip: NavigationTrip,
        val stillValid: () -> Boolean,
    )

    private val consumed = mutableSetOf<String>()
    private val registered = mutableMapOf<String, Launch>()

    internal fun dispatch(
        operation: NavigationOperation,
        trip: NavigationTrip,
        stillValid: () -> Boolean,
    ): NavigationActionResult {
        val effect = operation.effect
        val id = effect.operationId
        if (effect !is TripEffect.Start || id.isBlank()) return rejected(id)
        synchronized(registered) {
            if (!consumed.add(id)) return rejected(id)
            registered[id] = Launch(operation, trip.copy(waypoints = trip.waypoints.toList()), stillValid)
        }
        return dispatch(id, effect)
    }

    /** Claim before invoking a port, including when it fails or calls back synchronously. */
    internal fun dispatch(operationId: String, effect: TripEffect): NavigationActionResult {
        val launch = synchronized(registered) {
            if (registered[operationId]?.operation?.effect !== effect) return rejected(operationId)
            registered.remove(operationId)!!
        }
        val operation = launch.operation
        val plan = operation.plan
        val path = operation.pathId
        if (!launch.matchesTrip() || operation.replacing != null) return rejected(operationId)
        if (plan == null) {
            if (path != null || operation.trip.requirements.isNotEmpty() || operation.trip.preferences.isNotEmpty()) {
                return rejected(operationId)
            }
        } else if (!plan.executable || path !in plan.paths) return rejected(operationId)
        fun valid() = (plan == null || nowMs() < plan.expiresAtMs) && launch.stillValid()
        if (!runCatching { valid() }.getOrDefault(false)) return rejected(operationId)
        return try {
            start(operationId, launch.trip, plan?.id, path, ::valid)
        } catch (_: Exception) {
            NavigationActionResult(operationId, NavigationActionStatus.UNKNOWN, "启动状态未知，请到地图确认")
        }
    }

    private fun Launch.matchesTrip(): Boolean {
        val source = operation.trip
        val targets = trip.waypoints + trip.destination
        if (source.purpose != Purpose.NAVIGATE || !source.ready || source.stops.size != targets.size) return false
        return source.stops.indices.all { index ->
            val place = source.stops[index].selected ?: return false
            val target = targets[index]
            target.coordinateSystem == NavigationCoordinateSystem.GCJ02 && place.name == target.name &&
                (place.point.crs == Crs.WGS84 ||
                    (place.point.lat == target.latitude && place.point.lon == target.longitude))
        }
    }

    private fun rejected(id: String) = NavigationActionResult(
        id, NavigationActionStatus.FAILED, "", NavigationActionError.STALE_TASK,
    )
}
