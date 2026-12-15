package com.autovoice.voicebusiness.navigation

import com.autovoice.voicebusiness.dialog.DialogueTask
import com.autovoice.voicebusiness.dialog.InputExpectation
import com.autovoice.voicebusiness.dialog.TaskDialogueCoordinator
import com.autovoice.voicebusiness.dialog.TaskEnd
import com.autovoice.voicebusiness.dialog.TaskEndReason
import com.autovoice.voicebusiness.dialog.TaskIdentity
import com.autovoice.voicebusiness.dialog.TaskStatus

enum class NavigationCoordinateSystem { GCJ02, WGS84 }

data class NavigationTarget(
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val coordinateSystem: NavigationCoordinateSystem = NavigationCoordinateSystem.GCJ02,
) {
    init {
        require(name.isNotBlank())
        require(latitude.isFinite() && latitude in -90.0..90.0)
        require(longitude.isFinite() && longitude in -180.0..180.0)
    }
}

data class NavigationTrip(
    val destination: NavigationTarget,
    val waypoints: List<NavigationTarget> = emptyList(),
)

enum class NavigationHandoff { NONE, OPENING, ACCEPTED, FAILED }

data class NavigationSelectionContext(
    val selectionId: String?,
    val candidates: List<NavigationExecutor.NavigationCandidate>,
    val selectedCandidateId: String? = null,
    val requiresTaskIdentity: Boolean = false,
    val draft: NavigationTripDraft? = null,
    val routePreviewPreference: RoutePreference? = null,
)

data class NavigationSnapshot(
    val candidateVersion: Long = 0,
    val taskId: String? = null,
    val interactionId: String? = null,
    val taskStatus: TaskStatus? = null,
    val selectionId: String? = null,
    val candidates: List<NavigationExecutor.NavigationCandidate> = emptyList(),
    val expectation: InputExpectation? = null,
    val trip: NavigationTrip? = null,
    val destinationIsGps: Boolean = false,
    val handoff: NavigationHandoff = NavigationHandoff.NONE,
    val lastTaskEnd: TaskEnd? = null,
    val requiresTaskIdentity: Boolean = false,
    val draft: NavigationTripDraft? = null,
    val originTurnId: String? = null,
    val normalizingDraft: Boolean = false,
    val routePreviewPreference: RoutePreference? = null,
)

/** Navigation adapter for the generic multi-turn task coordinator. */
class NavigationSession(
    private val interactionIdProvider: (String) -> String = { turnId -> "interaction:$turnId" },
    private val publish: (NavigationSnapshot) -> Unit = {},
) {
    private var trip: NavigationTrip? = null
    private var destinationIsGps = false
    private var handoff = NavigationHandoff.NONE
    private var handoffGeneration = 0L
    private var handoffTask: TaskIdentity? = null
    private var lastTaskEnd: TaskEnd? = null
    private val tasks = TaskDialogueCoordinator<NavigationSelectionContext>(onChanged = ::onTaskChanged)

    @Volatile var snapshot = NavigationSnapshot()
        private set

    @Synchronized fun offer(
        candidates: List<NavigationExecutor.NavigationCandidate>,
        selectionId: String? = null,
        originTurnId: String,
        requiresTaskIdentity: Boolean = false,
        routePreviewPreference: RoutePreference? = null,
    ) {
        require(candidates.isNotEmpty() && originTurnId.isNotBlank())
        handoffGeneration++
        tasks.offer(
            legacyVersion = true,
            interactionId = interactionIdProvider(originTurnId),
            domain = DOMAIN,
            originTurnId = originTurnId,
            expectation = NAVIGATION_EXPECTATION,
            context = NavigationSelectionContext(selectionId, candidates.toList(), requiresTaskIdentity = requiresTaskIdentity, routePreviewPreference = routePreviewPreference),
        )
    }

    @Synchronized
    internal fun offerDraft(
        stops: List<NavigationDraftStop>, turnId: String, preference: RoutePreference? = null,
    ): NavigationTripDraft? {
        offerDraft(NavigationTripDraft(stops.toList(), 0, preference), interactionIdProvider(turnId), turnId)
        return snapshot.draft
    }

    @Synchronized
    internal fun selectDraftStop(revision: Long, candidateId: String): NavigationTripDraft? {
        val task = tasks.waiting(DOMAIN) ?: return null
        val draft = task.context.draft ?: return null
        if (task.identity.revision != revision) return null
        val next = draft.select(candidateId) ?: return null
        if (tasks.claim(task.identity) == null) return null
        offerDraft(next, task.identity.interactionId, task.originTurnId)
        return snapshot.draft
    }

    @Synchronized
    internal fun claimDraft(revision: Long, normalizing: Boolean = false): NavigationTripDraft? {
        val task = tasks.waiting(DOMAIN) ?: return null
        val draft = task.context.draft?.takeIf { it.isReady } ?: return null
        if (task.identity.revision != revision || tasks.claim(
                task.identity,
                update = { if (normalizing) it else it.copy(draft = null) },
            ) == null) return null
        return draft.copy(revision = revision)
    }

    @Synchronized
    internal fun dismissDraft(revision: Long): Boolean {
        val task = tasks.active ?: return false
        if (task.identity.revision != revision || task.context.draft == null) return false
        return tasks.finish(task.identity, TaskEndReason.CANCELLED)
    }

    /** Validate the claimed draft and serialize the handoff with cancellation and replacement. */
    @Synchronized
    internal fun completeNormalization(
        revision: Long,
        complete: (NavigationTripDraft) -> NavigationActionResult,
    ): NavigationActionResult? {
        val task = tasks.active?.takeIf {
            it.status == TaskStatus.EXECUTING && it.identity.revision == revision
        } ?: return null
        val draft = task.context.draft ?: return null
        return complete(draft).also {
            // URI handoff finishes the claimed task itself. A failed conversion has no handoff.
            if (tasks.active?.identity == task.identity) finishClaimed(false)
        }
    }

    private fun cancellableTask(): DialogueTask<NavigationSelectionContext>? =
        tasks.active?.takeIf { it.status == TaskStatus.WAITING_INPUT || it.context.draft != null }

    private fun offerDraft(draft: NavigationTripDraft, interactionId: String, turnId: String) {
        handoffGeneration++
        val choices = draft.nextStopIndex?.let { draft.stops[it].choices }.orEmpty()
        tasks.offer(
            legacyVersion = true,
            interactionId = interactionId,
            domain = DOMAIN,
            originTurnId = turnId,
            expectation = NAVIGATION_EXPECTATION,
            context = NavigationSelectionContext(selectionId = null, candidates = choices, draft = draft, routePreviewPreference = draft.previewPreference),
        )
    }

    /** Compatibility/manual expiry entry; version is the task revision. */
    @Synchronized fun expire(version: Long): Boolean {
        val task = tasks.waiting(DOMAIN) ?: return false
        if (task.identity.revision != version) return false
        return tasks.finishWaiting(task.identity, TaskEndReason.EXPIRED)
    }

    @Synchronized fun cancelSelection(selectionId: String? = null, expected: TaskIdentity? = null): Boolean {
        val task = cancellableTask() ?: return false
        if (expected != null && expected != task.identity) return false
        if (selectionId != null && selectionId != task.context.selectionId) return false
        return tasks.finish(task.identity, TaskEndReason.CANCELLED)
    }

    /** Atomically reserves a displayed candidate for either a voice or UI selection. */
    @Synchronized fun claimSelection(
        selectionId: String,
        candidateId: String,
        expected: TaskIdentity? = null,
    ): NavigationExecutor.NavigationCandidate? {
        val task = tasks.waiting(DOMAIN) ?: return null
        if (expected != null && expected != task.identity) return null
        if (task.context.draft != null) return null
        var selected: NavigationExecutor.NavigationCandidate? = null
        val claimed = tasks.claim(
            identity = task.identity,
            accepts = { context ->
                selected = context.candidates.singleOrNull { it.candidateId == candidateId }
                context.selectionId == selectionId && selected != null
            },
            update = { it.copy(selectedCandidateId = candidateId) },
        ) ?: return null
        return selected.takeIf { claimed.status == TaskStatus.EXECUTING }
    }

    @Synchronized fun abortSelection(
        reason: TaskEndReason = TaskEndReason.REPLACED, expected: TaskIdentity? = null,
    ): Boolean = cancellableTask()?.takeIf { expected == null || expected == it.identity }
        ?.let { tasks.finish(it.identity, reason) } ?: false

    /** Only the exact failed context is closed; late protocol errors cannot close a new list. */
    @Synchronized fun contextMissing(ref: NavigationTaskContextRef): Boolean {
        val task = tasks.waiting(DOMAIN) ?: return false
        if (task.identity != TaskIdentity(ref.interactionId, ref.taskId, ref.revision) ||
            task.context.selectionId != ref.selectionId) return false
        return tasks.finishWaiting(task.identity, TaskEndReason.ABORTED)
    }

    /** Interaction validity belongs to DM, never to arbitration or navigation execution. */
    @Synchronized fun onInteractionChanged(activeInteractionId: String?) {
        val task = cancellableTask() ?: return
        if (task.identity.interactionId != activeInteractionId) {
            tasks.finish(task.identity, TaskEndReason.ABORTED)
        }
    }

    @Synchronized internal fun finishClaimed(accepted: Boolean) {
        val task = tasks.active?.takeIf { it.status == TaskStatus.EXECUTING } ?: return
        tasks.finish(task.identity, if (accepted) TaskEndReason.COMPLETED else TaskEndReason.FAILED)
    }

    @Synchronized fun beginHandoff(value: NavigationTrip, gps: Boolean = false): Long {
        handoffTask = tasks.active?.takeIf { it.status == TaskStatus.EXECUTING }?.identity
        val generation = ++handoffGeneration
        destinationIsGps = gps
        trip = value.copy(waypoints = value.waypoints.toList())
        handoff = NavigationHandoff.OPENING
        publishSnapshot(tasks.active, null)
        return generation
    }

    @Synchronized fun finishHandoff(generation: Long, accepted: Boolean) {
        if (generation != handoffGeneration) return
        handoff = if (accepted) NavigationHandoff.ACCEPTED else NavigationHandoff.FAILED
        val task = tasks.active
        if (task?.status == TaskStatus.EXECUTING && task.identity == handoffTask) {
            tasks.finish(task.identity, if (accepted) TaskEndReason.COMPLETED else TaskEndReason.FAILED)
        } else {
            publishSnapshot(task, null)
        }
    }

    fun activeExpectation(): InputExpectation? = tasks.waiting(DOMAIN)?.expectation

    fun activeIdentity(): TaskIdentity? = tasks.waiting(DOMAIN)?.identity

    @Synchronized private fun onTaskChanged(
        task: DialogueTask<NavigationSelectionContext>?,
        end: TaskEnd?,
    ) {
        if (end != null) lastTaskEnd = end
        publishSnapshot(task, end)
    }

    private fun publishSnapshot(task: DialogueTask<NavigationSelectionContext>?, end: TaskEnd?) {
        val waiting = task?.takeIf { it.status == TaskStatus.WAITING_INPUT }
        snapshot = NavigationSnapshot(
            candidateVersion = task?.identity?.revision ?: end?.identity?.revision
                ?: snapshot.candidateVersion,
            taskId = task?.identity?.taskId,
            interactionId = task?.identity?.interactionId,
            taskStatus = task?.status,
            originTurnId = task?.originTurnId,
            selectionId = task?.context?.selectionId,
            candidates = waiting?.context?.candidates ?: emptyList(),
            expectation = waiting?.expectation,
            trip = trip,
            destinationIsGps = destinationIsGps,
            handoff = handoff,
            lastTaskEnd = lastTaskEnd,
            requiresTaskIdentity = task?.context?.requiresTaskIdentity ?: false,
            draft = task?.context?.draft?.copy(revision = task.identity.revision),
            normalizingDraft = task?.status == TaskStatus.EXECUTING && task.context.draft != null,
            routePreviewPreference = waiting?.context?.routePreviewPreference,
        )
        publish(snapshot)
    }

    companion object {
        const val DOMAIN = "navigation"
        val NAVIGATION_EXPECTATION = InputExpectation("navigation_candidate", 30_000L)
    }
}
