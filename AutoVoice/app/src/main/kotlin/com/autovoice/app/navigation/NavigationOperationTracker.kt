package com.autovoice.app.navigation

import com.autovoice.business.navigation.MapOperationSink
import java.util.UUID

internal typealias NavigationOperation = com.autovoice.business.navigation.MapOperation
internal typealias NavigationOutcome = com.autovoice.business.navigation.MapOutcome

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
) : MapOperationSink {
    private data class Pending(
        val operation: NavigationOperation,
        val startMs: Long,
        val recorder: ((NavigationOperationSample) -> Unit)?,
    )
    private val pending = mutableMapOf<String, Pending>()
    private val launches = mutableSetOf<String>()

    /** Calls posted by the business dispatcher may race or re-enter during a map callback. */
    @Synchronized
    override fun claimLaunch(operationId: String): Boolean = operationId.isNotBlank() && launches.add(operationId)

    @Synchronized
    override fun begin(operation: NavigationOperation): String {
        val id = "navigation-${UUID.randomUUID()}"
        pending[id] = Pending(operation, elapsedMs(), runCatching { captureRecorder() }.getOrNull())
        return id
    }

    @Synchronized
    override fun finish(id: String?, outcome: NavigationOutcome) {
        val attempt = pending.remove(id) ?: return
        report(requireNotNull(id), attempt, outcome, elapsedMs())
    }

    private fun report(id: String, attempt: Pending, outcome: NavigationOutcome, endMs: Long) {
        val durationMs = (endMs - attempt.startMs).coerceAtLeast(0)
        // A reporting failure cannot change a map decision or cause a retry.
        runCatching {
            attempt.recorder?.invoke(NavigationOperationSample(id, attempt.operation, outcome, durationMs))
        }
    }

    /** An SDK trip needs its ID before reservation. Only an actual call enters the submission cohort. */
    @Synchronized
    fun submitted(id: String, authorization: String): () -> Unit {
        val now = elapsedMs()
        val current = pending.getValue(id)
        pending[id] = current.copy(operation = NavigationOperation.SDK_SUBMIT, startMs = now)
        // Preserve the authorization end time but defer arbitrary recorder callbacks until after dispatch.
        val attempt = requireNotNull(pending.remove(authorization))
        return { report(authorization, attempt, NavigationOutcome.SUCCEEDED, now) }
    }

    @Synchronized
    fun finishPending(outcome: NavigationOutcome) {
        pending.keys.toList().forEach { finish(it, outcome) }
    }
}
