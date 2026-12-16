package com.autovoice.voicebusiness.navigation

import com.autovoice.navigation.RoutePlan
import com.autovoice.navigation.Step
import com.autovoice.navigation.Trip
import com.autovoice.navigation.TripEffect
import com.autovoice.navigation.TripEvent
import com.autovoice.navigation.TripState
import com.autovoice.navigation.decide
import com.autovoice.voicebusiness.dialog.CommitResult
import com.autovoice.voicebusiness.dialog.DialogueTask
import com.autovoice.voicebusiness.dialog.InputExpectation
import com.autovoice.voicebusiness.dialog.TaskDialogueCoordinator
import com.autovoice.voicebusiness.dialog.TaskEnd
import com.autovoice.voicebusiness.dialog.TaskEndReason
import com.autovoice.voicebusiness.dialog.TaskIdentity
import com.autovoice.voicebusiness.dialog.TaskStamp
import com.autovoice.voicebusiness.dialog.TaskUpdate

typealias Admission = CommitResult

/** Supplied by the local presenter after rendering or speaking the actual options. */
data class PresentedChoices(
    val identity: TaskIdentity,
    val expectationId: String,
    val targetId: String,
    val orderedIds: List<String>,
    val startOffered: Boolean = false,
) {
    init {
        require(expectationId.isNotBlank() && targetId.isNotBlank())
        require(orderedIds.size in 1..3 && orderedIds.none(String::isBlank))
        require(orderedIds.distinct().size == orderedIds.size)
    }
}

data class InputSnapshot(
    val turnId: String, val sessionEpoch: Long, val stamp: TaskStamp, val presented: PresentedChoices?,
)

data class NavigationOperation(
    val identity: TaskIdentity,
    val trip: Trip,
    val effect: TripEffect,
    val plan: RoutePlan?,
    val pathId: String?,
    val replacing: String?,
)

/** One owner per connection generation. A callback is never admitted as user input. */
class NavigationTaskUseCase(
    private val sessionEpoch: Long,
    onChanged: (DialogueTask<TripState>?, TaskEnd?) -> Unit = { _, _ -> },
    private val dispatch: (NavigationOperation) -> Unit,
) {
    private val tasks = TaskDialogueCoordinator(onChanged = onChanged)
    val current: DialogueTask<TripState>? get() = tasks.active

    fun capture(turnId: String, sessionEpoch: Long, presented: PresentedChoices? = null): InputSnapshot =
        InputSnapshot(turnId, sessionEpoch, tasks.stamp(), presented?.copy(orderedIds = presented.orderedIds.toList()))

    fun submit(input: InputSnapshot, event: TripEvent): Admission {
        if (input.sessionEpoch != sessionEpoch) return Admission.STALE
        if (input.turnId.isBlank()) return Admission.REJECTED
        val turnId = when (event) {
            is TripEvent.Planned, is TripEvent.ResolvedStop, is TripEvent.Prepared,
            is TripEvent.OperationFailed -> return Admission.REJECTED
            is TripEvent.Choose -> event.userTurn
            is TripEvent.Confirm -> event.userTurn
            is TripEvent.SavedShortcut -> event.userTurn
            is TripEvent.Navigate -> event.userTurn
            else -> input.turnId
        }
        if (turnId != input.turnId) return Admission.REJECTED
        val shown = input.presented
        if (shown != null && shown.identity != input.stamp.identity) return Admission.STALE
        return tasks.commit(input.stamp, "navigation", turnId) { active ->
            val replace = event is TripEvent.Offer || event is TripEvent.SavedShortcut
            if (active == null && !replace && event != TripEvent.Cancel) return@commit null
            val admitted = when (event) {
                is TripEvent.Choose -> {
                    if (shown == null || shown.targetId != event.stopId || event.candidateId !in shown.orderedIds)
                        return@commit null
                    event.copy(startOffered = shown.startOffered)
                }
                is TripEvent.ChooseRoute -> {
                    if (shown == null || shown.targetId != event.planId || event.pathId !in shown.orderedIds)
                        return@commit null
                    event
                }
                else -> event
            }
            update(active?.context ?: TripState.empty(), admitted, replace)
        }
    }

    fun complete(operation: NavigationOperation, result: TripEvent): Admission {
        val identity = operation.identity
        val id = operation.effect.operationId
        val stamp = tasks.stamp()
        if (stamp.identity != identity) return Admission.STALE
        return tasks.commit(stamp, "navigation", id) { task ->
            val state = task?.context ?: return@commit null
            if (!state.matches(operation)) return@commit null
            if (result is TripEvent.OperationFailed && operation.effect !is TripEffect.Start) return@commit update(state, result)
            when (operation.effect) {
                is TripEffect.ResolveStop -> if (result !is TripEvent.ResolvedStop) return@commit null
                is TripEffect.Preview, is TripEffect.Replan -> if (result !is TripEvent.Planned) return@commit null
                is TripEffect.Prepare -> if (result !is TripEvent.Prepared) return@commit null
                is TripEffect.Start -> return@commit null
            }
            update(state, result)
        }
    }

    /** A retained id alone cannot change the effect type or its trip snapshot. */
    fun owns(operation: NavigationOperation): Boolean {
        val task = current ?: return false
        return task.identity == operation.identity && task.context.matches(operation)
    }

    private fun TripState.matches(operation: NavigationOperation) =
        pendingOperation == operation.effect.operationId && trip == operation.trip && plan == operation.plan &&
            pathId == operation.pathId && replacing == operation.replacing && when (val effect = operation.effect) {
                is TripEffect.Start -> step == Step.STARTING
                is TripEffect.Prepare -> step == Step.PREPARING
                is TripEffect.Preview, is TripEffect.Replan -> step == Step.PLANNING
                is TripEffect.ResolveStop -> step == Step.RESOLVING && expectedStopId == effect.stopId &&
                    trip.stops.any { it.id == effect.stopId && it.query == effect.query }
            }

    /** After dispatch the physical map session owns late facts, never this input slot. */
    fun dispatched(operation: NavigationOperation): Boolean {
        val state = current?.context ?: return false
        if (operation.effect !is TripEffect.Start || state.step != Step.STARTING || !state.matches(operation)) return false
        return tasks.finish(operation.identity, TaskEndReason.COMPLETED)
    }

    private fun update(state: TripState, event: TripEvent, replace: Boolean = false): TaskUpdate<TripState>? {
        val transition = decide(state, event)
        val next = transition.next
        if (next === state || (!replace && next == state)) return null
        val end = if (next.step == Step.CLOSED) TaskEndReason.CANCELLED else null
        val expectation = if (next.pendingOperation == null && end == null) {
            InputExpectation(next.step.name, 30_000L)
        } else null
        return TaskUpdate(next, expectation, replace, end) { task ->
            for (effect in transition.effects) {
                if (current?.identity == task.identity) {
                    dispatch(NavigationOperation(task.identity, next.trip, effect, next.plan, next.pathId, next.replacing))
                }
            }
        }
    }
}
