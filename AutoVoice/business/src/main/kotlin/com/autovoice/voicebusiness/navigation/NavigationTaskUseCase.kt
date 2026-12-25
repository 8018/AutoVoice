package com.autovoice.voicebusiness.navigation

import com.autovoice.business.api.CommitResult
import com.autovoice.business.api.DialogueTask
import com.autovoice.business.api.InputExpectation
import com.autovoice.business.api.TaskCoordinator
import com.autovoice.business.api.TaskEnd
import com.autovoice.business.api.TaskEndReason
import com.autovoice.business.api.TaskKey
import com.autovoice.business.api.TaskStamp
import com.autovoice.business.api.TaskUpdate
import com.autovoice.navigation.RoutePlan
import com.autovoice.navigation.Step
import com.autovoice.navigation.Trip
import com.autovoice.navigation.TripEffect
import com.autovoice.navigation.TripEvent
import com.autovoice.navigation.TripState
import com.autovoice.navigation.decide

typealias Admission = CommitResult

/** Supplied by the local presenter after rendering or speaking the actual options. */
data class PresentedChoices(
    val identity: TaskKey,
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
    val identity: TaskKey,
    val trip: Trip,
    val effect: TripEffect,
    val plan: RoutePlan?,
    val pathId: String?,
    val replacing: String?,
)

/**
 * One navigation policy instance per connection generation. It consumes the shared coordinator
 * owned by the DM instance when provided; the local fallback keeps domain unit tests independent.
 */
class NavigationTaskUseCase(
    private val sessionEpoch: Long,
    onChanged: (DialogueTask<TripState>?, TaskEnd?) -> Unit = { _, _ -> },
    private val dispatch: (NavigationOperation) -> Unit,
    sharedTasks: TaskCoordinator<Any>? = null,
    private val currentSessionId: () -> String = { "navigation-session-$sessionEpoch" },
) : AutoCloseable {
    private val tasks = sharedTasks ?: TaskCoordinator<Any>()
    private var announced = false
    @Volatile private var currentProjection: DialogueTask<TripState>? = null

    private val registration = tasks.observe { task, end ->
        if (task != null) {
            if (task.domain == "navigation") {
                val typed = current ?: return@observe
                announced = true
                onChanged(typed, null)
            }
        } else if (announced) {
            announced = false
            currentProjection = null
            onChanged(null, end)
        }
    }

    val current: DialogueTask<TripState>?
        get() {
            val active = tasks.active?.takeIf { it.domain == "navigation" } ?: run {
                currentProjection = null
                return null
            }
            val state = active.context as? TripState ?: return null
            val cached = currentProjection
            if (cached != null && cached.key == active.key && cached.status == active.status &&
                cached.expectation == active.expectation && cached.context === state
            ) return cached
            return DialogueTask(active.key, active.domain, active.status, active.expectation, state)
                .also { currentProjection = it }
        }

    override fun close() {
        registration.close()
    }

    fun capture(turnId: String, sessionEpoch: Long, presented: PresentedChoices? = null): InputSnapshot =
        InputSnapshot(
            turnId,
            sessionEpoch,
            tasks.stamp(turnId),
            presented?.copy(orderedIds = presented.orderedIds.toList()),
        )

    /** Re-open the same waiting question after clarification without changing its candidates. */
    fun refresh(input: InputSnapshot): Admission {
        if (input.sessionEpoch != sessionEpoch || input.turnId.isBlank()) return Admission.STALE
        val active = tasks.active ?: return Admission.STALE
        if (active.key != input.stamp.key || active.status != com.autovoice.business.api.TaskStatus.WAITING_INPUT) {
            return Admission.STALE
        }
        return if (tasks.advance(active.key) { it } != null) Admission.ACCEPTED else Admission.STALE
    }

    /** Ends only the still-waiting question identified by [key]; stale UI timers are no-ops. */
    fun expireWaiting(key: TaskKey): Boolean =
        if (current?.key == key) tasks.finishWaiting(key, TaskEndReason.EXPIRED) else false

    fun submit(input: InputSnapshot, event: TripEvent): Admission {
        if (input.sessionEpoch != sessionEpoch) return Admission.STALE
        if (input.turnId.isBlank()) return Admission.REJECTED
        val recordId = when (event) {
            is TripEvent.Planned, is TripEvent.ResolvedStop, is TripEvent.Prepared,
            is TripEvent.OperationFailed -> return Admission.REJECTED
            is TripEvent.Choose -> event.userTurn
            is TripEvent.Confirm -> event.userTurn
            is TripEvent.SavedShortcut -> event.userTurn
            is TripEvent.Navigate -> event.userTurn
            else -> input.turnId
        }
        if (recordId != input.turnId) return Admission.REJECTED
        val shown = input.presented
        if (shown != null && shown.identity != input.stamp.key) return Admission.STALE
        return tasks.commit(input.stamp, currentSessionId(), "navigation", recordId) { anyTask ->
            val replace = event is TripEvent.Offer || event is TripEvent.SavedShortcut
            val active = anyTask?.asNavigation()
            if (anyTask != null && active == null && !replace) return@commit null
            if (anyTask == null && !replace && event != TripEvent.Cancel) return@commit null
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
        val stamp = tasks.stamp(id)
        if (stamp.key != identity) return Admission.STALE
        return tasks.commit(stamp, identity.sessionId, "navigation", id) { anyTask ->
            val active = anyTask?.asNavigation() ?: return@commit null
            val state = active.context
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
        return task.key == operation.identity && task.context.matches(operation)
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

    private fun update(state: TripState, event: TripEvent, replace: Boolean = false): TaskUpdate<Any>? {
        val typed = updateTrip(state, event, replace) ?: return null
        return TaskUpdate(typed.context, typed.expectation, typed.replace, typed.end) { task ->
            val projection = task.asNavigation() ?: return@TaskUpdate
            typed.afterCommit(projection)
        }
    }

    private fun updateTrip(state: TripState, event: TripEvent, replace: Boolean = false): TaskUpdate<TripState>? {
        val transition = decide(state, event)
        val next = transition.next
        if (next === state || (!replace && next == state)) return null
        val end = if (next.step == Step.CLOSED) TaskEndReason.CANCELLED else null
        val expectation = if (next.pendingOperation == null && end == null) {
            InputExpectation(next.step.name, 30_000L)
        } else null
        return TaskUpdate(next, expectation, replace, end) { task ->
            for (effect in transition.effects) {
                if (current?.key == task.key) {
                    dispatch(NavigationOperation(task.key, next.trip, effect, next.plan, next.pathId, next.replacing))
                }
            }
        }
    }

    private fun DialogueTask<Any>.asNavigation(): DialogueTask<TripState>? {
        if (domain != "navigation") return null
        val state = context as? TripState ?: return null
        return DialogueTask(key, domain, status, expectation, state)
    }

}
