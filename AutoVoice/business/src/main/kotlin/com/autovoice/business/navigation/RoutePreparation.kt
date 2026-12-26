package com.autovoice.business.navigation

import com.autovoice.navigation.*
import java.util.UUID

sealed interface RouteDecision {
    data class Accepted(val event: TripEvent) : RouteDecision
    enum class Rejected : RouteDecision {
        ACTIVE_TRIP, HIGHWAYS, REQUIREMENTS, ADDRESS, PREFERENCES, NO_ROUTES, CHANGED, UNSUPPORTED, EVIDENCE,
    }
}

/** Session-scoped. The map adapter supplies paths, never business decisions or expiry times. */
class RoutePreparation(
    private val preparation: TripPreparation,
    private val active: () -> String?,
    private val embedded: () -> Boolean,
    private val plan: suspend (MapPlanRequest) -> List<MapRoute>?,
    private val now: () -> Long,
) {
    fun refinement(op: NavigationOperation, revised: Trip?): TripEvent.ResolvedStop? {
        val effect = op.effect as? TripEffect.ResolveStop ?: return null
        val stop = revised?.stops?.singleOrNull() ?: return null
        if (stop.id != effect.stopId || revised.queryRef.isNullOrBlank() ||
            revised.purpose != op.trip.purpose || revised.requirements != op.trip.requirements ||
            revised.preferences != op.trip.preferences) return null
        return TripEvent.ResolvedStop(effect.operationId, stop, requireNotNull(revised.queryRef))
    }

    suspend fun prepare(
        op: NavigationOperation,
        current: () -> Boolean,
        verify: suspend (TripSnapshot) -> Boolean,
    ): RouteDecision {
        val snapshot = TripSnapshot(op.identity, op.trip, op.plan, op.pathId, op.replacing)
        val id = op.effect.operationId
        if (op.replacing != null || active() != null) return RouteDecision.Rejected.ACTIVE_TRIP
        fun unsupported() = if (Routing.AVOID_HIGHWAYS in op.trip.requirements)
            RouteDecision.Rejected.HIGHWAYS else RouteDecision.Rejected.REQUIREMENTS
        val local = embedded()
        if (op.trip.requirements.isNotEmpty() && !local) return unsupported()
        val ready = preparation.prepareTrip(snapshot) as? Preparation.Ready
            ?: return RouteDecision.Rejected.ADDRESS
        val preview = op.effect !is TripEffect.Prepare
        var firstPlan: RoutePlan? = null
        var verified = ready.verified
        if (op.plan == null && local) {
            if (op.trip.preferences.size > 1) return RouteDecision.Rejected.PREFERENCES
            val preference = op.trip.preferences.singleOrNull()?.let { RoutePreference.valueOf(it.name) }
                ?: RoutePreference.DEFAULT
            val request = MapPlanRequest(UUID.randomUUID().toString(), ready.trip, null, preference,
                requirements = op.trip.requirements.toSet())
            val routes = plan(request).orEmpty()
            if (!current() || active() != null || !embedded()) return RouteDecision.Rejected.CHANGED
            if (routes.size !in 1..3 || routes.any { it.id.isBlank() } || routes.distinctBy { it.id }.size != routes.size)
                return RouteDecision.Rejected.NO_ROUTES
            val proof = routes.associate { it.id to it.provenRequirements.toSet() }
                .filterValues { it.containsAll(op.trip.requirements) }
            if (proof.isEmpty()) return unsupported()
            val sdk = RoutePlan(request.id, proof.keys.toList(), true, now() + PLAN_TTL_MS)
            if (!preparation.bindSdkPlan(snapshot, ready, sdk, proof)) return RouteDecision.Rejected.CHANGED
            if (preview) return RouteDecision.Accepted(TripEvent.Planned(id, sdk))
            firstPlan = sdk
            verified = proof.values.singleOrNull().orEmpty()
        } else if (preview || (op.plan == null && (op.trip.preferences.isNotEmpty() || op.trip.requirements.isNotEmpty()))) {
            return RouteDecision.Rejected.UNSUPPORTED
        }
        if (!verify(snapshot)) return RouteDecision.Rejected.EVIDENCE
        val at = now()
        val route = firstPlan ?: op.plan
        if (!current() || active() != null || !preparation.valid(snapshot) ||
            (route != null && (!embedded() || at >= route.expiresAtMs))) return RouteDecision.Rejected.CHANGED
        return RouteDecision.Accepted(TripEvent.Prepared(id, true, verified, at, firstPlan))
    }

    private companion object {
        const val PLAN_TTL_MS = 60_000L
    }
}
