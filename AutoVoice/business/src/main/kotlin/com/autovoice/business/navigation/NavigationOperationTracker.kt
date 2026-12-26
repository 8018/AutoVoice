package com.autovoice.business.navigation

import java.util.UUID

data class NavigationOperationSample(
    val id: String,
    val operation: MapOperation,
    val outcome: MapOutcome,
    val durationMs: Long,
)

/** Pending IDs are local. Removing an ID before emitting makes late and duplicate callbacks harmless. */
class NavigationOperationTracker(
    private val elapsedMs: () -> Long,
    private val captureRecorder: () -> ((NavigationOperationSample) -> Unit)?,
) : MapOperationSink {
    private data class Pending(
        val operation: MapOperation,
        val startMs: Long,
        val recorder: ((NavigationOperationSample) -> Unit)?,
    )
    private val pending = mutableMapOf<String, Pending>()
    private val launches = mutableSetOf<String>()

    /** Calls posted by the business dispatcher may race or re-enter during a map callback. */
    @Synchronized
    override fun claimLaunch(operationId: String): Boolean = operationId.isNotBlank() && launches.add(operationId)

    @Synchronized
    override fun begin(operation: MapOperation): String {
        val id = "navigation-${UUID.randomUUID()}"
        pending[id] = Pending(operation, elapsedMs(), runCatching { captureRecorder() }.getOrNull())
        return id
    }

    @Synchronized
    override fun finish(id: String?, outcome: MapOutcome) {
        val attempt = pending.remove(id) ?: return
        report(requireNotNull(id), attempt, outcome, elapsedMs())
    }

    private fun report(id: String, attempt: Pending, outcome: MapOutcome, endMs: Long) {
        val durationMs = (endMs - attempt.startMs).coerceAtLeast(0)
        // A reporting failure cannot change a map decision or cause a retry.
        runCatching {
            attempt.recorder?.invoke(NavigationOperationSample(id, attempt.operation, outcome, durationMs))
        }
    }

    /** An SDK trip needs its ID before reservation. Only an actual call enters the submission cohort. */
    @Synchronized
    fun submitted(id: String, authorization: String, now: Long): () -> Unit {
        val current = pending.getValue(id)
        pending[id] = current.copy(operation = MapOperation.SDK_SUBMIT, startMs = now)
        // Preserve the authorization end time but defer arbitrary recorder callbacks until after dispatch.
        val attempt = requireNotNull(pending.remove(authorization))
        return { report(authorization, attempt, MapOutcome.SUCCEEDED, now) }
    }

    /** Do not call out to a clock or recorder between the last validity check and the opener. */
    @Synchronized
    fun submittingUri(id: String, now: Long) {
        pending[id] = pending.getValue(id).copy(operation = MapOperation.URI_SUBMIT, startMs = now)
    }

    @Synchronized
    fun finishPending(outcome: MapOutcome) {
        pending.keys.toList().forEach { finish(it, outcome) }
    }
}
