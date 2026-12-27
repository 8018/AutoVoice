package com.autovoice.business.navigation

import com.autovoice.navigation.*
import com.autovoice.business.navigation.RouteDecision.Rejected
import java.util.concurrent.CancellationException

/** Runs on the map owner thread. Only a committed operation can reach either external port. */
class TripDispatcher(
    private val input: NavigationInputSession,
    saved: (String) -> Place?,
    private val active: () -> String?,
    embedded: () -> Boolean,
    convertGps: (NavigationTarget) -> NavigationTarget?,
    plan: suspend (MapPlanRequest) -> List<MapRoute>?,
    private val refineStop: suspend (NavigationOperation, String, TripEffect.ResolveStop) -> Trip?,
    private val verifyStops: suspend (NavigationOperation, String, List<SelectionRef>) -> List<String>?,
    private val effects: NavigationEffects,
    private val feedback: (String) -> Unit,
    now: () -> Long = NavigationTiming::monotonicMs,
    private val audit: MapOperationSink? = null,
) {
    private val preparation = TripPreparation(saved, { input.current?.key == it }, convertGps, now = now)

    private val routes = RoutePreparation(preparation, active, embedded, plan, now)

    suspend fun dispatch(operation: NavigationOperation) {
        if (!current(operation)) return
        val request = if (operation.effect is TripEffect.Prepare) audit?.begin(MapOperation.TRIP_REQUEST) else null
        var outcome = MapOutcome.REJECTED
        try {
            when (val effect = operation.effect) {
                is TripEffect.ResolveStop -> refine(operation, effect)
                is TripEffect.Start -> start(operation)
                else -> prepare(operation)
            }
            val state = input.current?.context
            if (state?.step == Step.STARTING && state.pendingOperation == operation.effect.operationId) {
                outcome = MapOutcome.SUCCEEDED
            }
        } catch (cancelled: CancellationException) {
            outcome = MapOutcome.CANCELLED
            throw cancelled
        } catch (_: Exception) {
            outcome = MapOutcome.FAILED
            fail(operation, "暂时无法核对导航信息，请重新查询")
        } finally {
            if (request != null) audit?.finish(request, outcome)
        }
    }

    private fun current(op: NavigationOperation) = input.owns(op)

    private fun fail(op: NavigationOperation, message: String) {
        if (!current(op)) return
        if (op.effect is TripEffect.Start) input.dispatched(op)
        else input.complete(op, TripEvent.OperationFailed(op.effect.operationId))
        // The committed panel supplies the single final reply for an adopted place query.
        if (op.effect !is TripEffect.ResolveStop) feedback(message)
    }

    private suspend fun refine(op: NavigationOperation, effect: TripEffect.ResolveStop) {
        val revised = op.trip.queryRef?.let { refineStop(op, it, effect) }
        if (!current(op)) return
        val event = routes.refinement(op, revised) ?: return fail(op, "地点信息已变化，请重新查询完整行程")
        input.complete(op, event)
    }

    private fun NavigationOperation.snapshot() = TripSnapshot(identity, trip, plan, pathId, replacing)

    private suspend fun verify(op: NavigationOperation, snapshot: TripSnapshot): Boolean {
        if (!preparation.valid(snapshot) || active() != op.replacing) return false
        val before = TripEvidence(op.trip, active(), op.plan?.id, op.pathId)
        if (op.trip.queryRef == null || before.selections.isEmpty()) return true
        if (!current(op)) return false
        val verified = verifyStops(op, requireNotNull(op.trip.queryRef), before.selections) ?: return false
        if (!current(op)) return false
        val state = input.current?.context ?: return false
        if (!preparation.valid(snapshot)) return false
        val current = TripEvidence(state.trip, active(), state.plan?.id, state.pathId)
        return before.matches(current, "VALID", verified)
    }

    private suspend fun prepare(op: NavigationOperation) {
        when (val decision = routes.prepare(op, { current(op) }) { verify(op, it) }) {
            is RouteDecision.Accepted -> input.complete(op, decision.event)
            is Rejected -> fail(op, when (decision) {
                Rejected.ACTIVE_TRIP -> "当前地图不支持直接替换，请先确认在途导航"
                Rejected.HIGHWAYS -> "地图只能尽量少走高速，不能保证避开高速。如需修改，请重新说明行程。"
                Rejected.REQUIREMENTS -> "地图无法验证全部路线要求，请修改后重新确认"
                Rejected.ADDRESS -> "地址或路线已变化，或本机无法转换坐标，请重新确认"
                Rejected.PREFERENCES -> "当前地图一次只支持一种路线偏好"
                Rejected.NO_ROUTES -> "没有取得可供选择的本机路线，请重新查询"
                Rejected.CHANGED -> "行程已变化，请重新确认"
                Rejected.UNSUPPORTED -> "当前地图无法提供这项路线能力"
                Rejected.EVIDENCE -> "行程或地点条件已失效，请重新查询"
            })
        }
    }

    private fun start(op: NavigationOperation) {
        val snapshot = op.snapshot()
        val ready = preparation.prepareTrip(snapshot) as? Preparation.Ready
            ?: return fail(op, "地址或路线已变化，请重新确认")
        val result = effects.dispatch(op, ready.trip) {
            preparation.valid(snapshot) && active() == op.replacing && current(op)
        }
        if (input.dispatched(op)) {
            preparation.clear()
            result.userFeedback?.let(feedback)
        }
    }
}
