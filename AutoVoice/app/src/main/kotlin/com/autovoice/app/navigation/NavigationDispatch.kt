package com.autovoice.app.navigation

import com.autovoice.navigation.*
import com.autovoice.voicebusiness.navigation.*
import com.autovoice.voicebusiness.navigation.NavigationOperation as TripOperation
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException

/** Runs on the map owner thread. Only a committed operation can reach either external port. */
internal class NavigationDispatch(
    private val input: NavigationInputController,
    saved: (String) -> Place?,
    private val active: () -> String?,
    private val embedded: () -> Boolean,
    convertGps: (NavigationTarget) -> NavigationTarget?,
    private val plan: suspend (MapPlanRequest) -> List<MapRoute>?,
    private val query: suspend (Map<String, Any?>) -> JsonObject?,
    private val effects: NavigationEffects,
    private val feedback: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val audit: NavigationOperationTracker? = null,
) {
    private val adapter = NavigationWireAdapter(saved)
    private val preparation = TripPreparation(saved, { input.current?.identity == it }, convertGps, now = now)

    suspend fun dispatch(operation: TripOperation) {
        if (!current(operation)) return
        val request = if (operation.effect is TripEffect.Prepare) audit?.begin(NavigationOperation.TRIP_REQUEST) else null
        var outcome = NavigationOutcome.REJECTED
        try {
            when (val effect = operation.effect) {
                is TripEffect.ResolveStop -> refine(operation, effect)
                is TripEffect.Start -> start(operation)
                else -> prepare(operation)
            }
            val state = input.current?.context
            if (state?.step == Step.STARTING && state.pendingOperation == operation.effect.operationId) {
                outcome = NavigationOutcome.SUCCEEDED
            }
        } catch (cancelled: CancellationException) {
            outcome = NavigationOutcome.CANCELLED
            throw cancelled
        } catch (_: Exception) {
            outcome = NavigationOutcome.FAILED
            fail(operation, "暂时无法核对导航信息，请重新查询")
        } finally {
            if (request != null) audit?.finish(request, outcome)
        }
    }

    private fun current(op: TripOperation) = input.contextFor(op) != null

    private fun fail(op: TripOperation, message: String) {
        if (!current(op)) return
        if (op.effect is TripEffect.Start) input.dispatched(op)
        else input.complete(op, TripEvent.OperationFailed(op.effect.operationId))
        feedback(message)
    }

    private suspend fun read(op: TripOperation, fields: Map<String, Any?>): JsonObject? {
        val context = input.contextFor(op) ?: return null
        val ref = op.trip.queryRef ?: return null
        val result = query(fields + mapOf("navigationContext" to context, "operationId" to op.effect.operationId,
            "queryRef" to ref)) ?: return null
        return result.takeIf { current(op) && it["status"]?.asString == "VALID" }
    }

    private suspend fun refine(op: TripOperation, effect: TripEffect.ResolveStop) {
        val response = read(op, mapOf("action" to "REFINE", "stopIds" to listOf(effect.stopId),
            "refinement" to effect.query))
        val revised = response?.getAsJsonObject("resolution")?.let(adapter::decodeResolution)
        val stop = revised?.stops?.singleOrNull()
        if (revised == null || stop == null || stop.id != effect.stopId || revised.queryRef.isNullOrBlank() ||
            revised.purpose != op.trip.purpose || revised.requirements != op.trip.requirements ||
            revised.preferences != op.trip.preferences) return fail(op, "地点信息已变化，请重新查询完整行程")
        input.complete(op, TripEvent.ResolvedStop(effect.operationId, stop, revised.queryRef))
    }

    private fun TripOperation.snapshot() = TripSnapshot(identity, trip, plan, pathId, replacing)

    private suspend fun verify(op: TripOperation, snapshot: TripSnapshot): Boolean {
        if (!preparation.valid(snapshot) || active() != op.replacing) return false
        val before = TripEvidence(op.trip, active(), op.plan?.id, op.pathId)
        if (op.trip.queryRef == null || before.selections.isEmpty()) return true
        val result = read(op, mapOf("action" to "REVALIDATE",
            "stopIds" to before.selections.map { it.stopId },
            "candidateIds" to before.selections.map { it.candidateId },
            "evidenceRefs" to before.selections.map { it.evidenceRef })) ?: return false
        val state = input.current?.context ?: return false
        if (!preparation.valid(snapshot)) return false
        val current = TripEvidence(state.trip, active(), state.plan?.id, state.pathId)
        return before.matches(current, result["status"].asString, result["evidenceRefs"].asJsonArray.map { it.asString })
    }

    private suspend fun prepare(op: TripOperation) {
        val snapshot = op.snapshot()
        val id = op.effect.operationId
        if (op.replacing != null || active() != null) return fail(op, "当前地图不支持直接替换，请先确认在途导航")
        fun unsupported() {
            val message = if (Routing.AVOID_HIGHWAYS in op.trip.requirements)
                "地图只能尽量少走高速，不能保证避开高速。如需修改，请重新说明行程。"
            else "地图无法验证全部路线要求，请修改后重新确认"
            fail(op, message)
        }
        if (op.trip.requirements.isNotEmpty() && !embedded()) return unsupported()
        val ready = preparation.prepareTrip(snapshot) as? Preparation.Ready
            ?: return fail(op, "地址或路线已变化，或本机无法转换坐标，请重新确认")
        val preview = op.effect !is TripEffect.Prepare
        var firstPlan: RoutePlan? = null
        var verified = ready.verified
        if (op.plan == null && embedded()) {
            if (op.trip.preferences.size > 1) return fail(op, "当前地图一次只支持一种路线偏好")
            val preference = op.trip.preferences.singleOrNull()?.let { RoutePreference.valueOf(it.name) }
                ?: RoutePreference.DEFAULT
            val request = MapPlanRequest(java.util.UUID.randomUUID().toString(), ready.trip, null, preference,
                requirements = op.trip.requirements.toSet())
            val routes = plan(request).orEmpty()
            if (routes.isEmpty() || routes.size > 3 || routes.distinctBy { it.id }.size != routes.size)
                return fail(op, "没有取得可供选择的本机路线，请重新查询")
            val proof = routes.associate { it.id to it.provenRequirements.toSet() }
                .filterValues { it.containsAll(op.trip.requirements) }
            if (proof.isEmpty()) return unsupported()
            val sdk = RoutePlan(request.id, proof.keys.toList(), true, now() + 60_000L)
            if (!preparation.bindSdkPlan(snapshot, ready, sdk, proof)) return fail(op, "行程已变化，请重新确认")
            if (preview) {
                input.complete(op, TripEvent.Planned(id, sdk))
                return
            }
            firstPlan = sdk
            verified = proof.values.singleOrNull().orEmpty()
        } else if (preview || (op.plan == null && (op.trip.preferences.isNotEmpty() || op.trip.requirements.isNotEmpty()))) {
            return fail(op, "当前地图无法提供这项路线能力")
        }
        if (!verify(op, snapshot)) return fail(op, "行程或地点条件已失效，请重新查询")
        input.complete(op, TripEvent.Prepared(id, true, verified, now(), firstPlan))
    }

    private fun start(op: TripOperation) {
        val snapshot = op.snapshot()
        val ready = preparation.prepareTrip(snapshot) as? Preparation.Ready
            ?: return fail(op, "地址或路线已变化，请重新确认")
        val result = effects.dispatch(op, ready.trip) {
            current(op) && active() == op.replacing && preparation.valid(snapshot)
        }
        if (input.dispatched(op)) {
            preparation.clear()
            result.userFeedback?.let(feedback)
        }
    }
}
