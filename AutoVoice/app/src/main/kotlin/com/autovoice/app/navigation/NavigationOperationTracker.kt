package com.autovoice.app.navigation

import java.util.UUID

internal enum class NavigationOperation {
    PLAN, START, STOP, SEARCH, CANCEL_SEARCH, MAP_VISIBILITY, MAP_CONTROL, AUDIO_MUTE, AUDIO_VOLUME,
    TRIP_REQUEST, TRIP_AUTHORIZATION, SDK_SUBMIT, URI_SUBMIT,
}

internal enum class NavigationOutcome {
    SUCCEEDED, ACCEPTED, HANDED_OFF, UNKNOWN, UNSUPPORTED, MISSING_LOCATION, FAILED, TIMEOUT, CANCELLED, NO_RESULTS, REJECTED,
}

internal data class NavigationOperationSample(
    val id: String,
    val operation: NavigationOperation,
    val outcome: NavigationOutcome,
    val durationMs: Long,
)

/** Pending IDs are local. Removing an ID before emitting makes late and duplicate callbacks harmless. */
internal class NavigationOperationTracker(
    private val elapsedMs: () -> Long,
    private val captureRecorder: () -> ((NavigationOperationSample) -> Unit)?,
) {
    private data class Pending(
        val operation: NavigationOperation,
        val startMs: Long,
        val recorder: ((NavigationOperationSample) -> Unit)?,
    )
    private val pending = mutableMapOf<String, Pending>()
    private val launches = mutableSetOf<String>()

    /** Calls posted by the business dispatcher may race or re-enter during a map callback. */
    @Synchronized
    fun claimLaunch(operationId: String): Boolean = operationId.isNotBlank() && launches.add(operationId)

    @Synchronized
    fun begin(operation: NavigationOperation): String {
        val id = "navigation-${UUID.randomUUID()}"
        pending[id] = Pending(operation, elapsedMs(), runCatching { captureRecorder() }.getOrNull())
        return id
    }

    @Synchronized
    fun finish(id: String?, outcome: NavigationOutcome) {
        val attempt = pending.remove(id) ?: return
        val durationMs = (elapsedMs() - attempt.startMs).coerceAtLeast(0)
        // A reporting failure cannot change a map decision or cause a retry.
        runCatching {
            attempt.recorder?.invoke(NavigationOperationSample(requireNotNull(id), attempt.operation, outcome, durationMs))
        }
    }

    /** An SDK trip needs its ID before reservation. Only an actual call enters the submission cohort. */
    @Synchronized
    fun submitted(id: String) {
        val current = pending[id] ?: return
        pending[id] = current.copy(operation = NavigationOperation.SDK_SUBMIT, startMs = elapsedMs())
    }

    @Synchronized
    fun finishPending(outcome: NavigationOutcome) {
        pending.keys.toList().forEach { finish(it, outcome) }
    }
}
