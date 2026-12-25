package com.autovoice.voiceengine.arbiter
import com.autovoice.voiceengine.api.arbiter.DecisionSink

import com.autovoice.voicecore.NluResult
import com.autovoice.voicecore.Reply
import com.autovoice.voiceengine.api.EngineResult

/** Engine composition boundary for the candidate pipeline. */
interface SemanticArbitration : AutoCloseable {
    fun openTurn(
        turnId: String,
        select: (EngineResult) -> EngineResult? = { it },
        output: (ArbitrationOutput) -> Unit,
    )
    fun submitCloud(turnId: String, reply: Reply)
    fun submitLocal(turnId: String, nlu: NluResult, admission: LocalAdmission = LocalAdmission.WAIT_FOR_CLOUD,
                    immediateReason: String = "cloud_unreachable")
    fun submitPending(turnId: String)
    fun submitCloudUnavailable(turnId: String, reason: String = "cloud_unreachable")
}

fun createSemanticArbitration(
    cloudWaitMs: Long,
    sink: DecisionSink,
    trace: (String, String, String, Map<String, Any?>) -> Unit,
): SemanticArbitration = OnDeviceRaceArbiter(cloudWaitMs = cloudWaitMs, sink = sink, onTurnEvent = { id, event ->
    when (event) {
        is OnDeviceArbiterEvent.Received -> trace(id, "device_arbiter_received", "info", mapOf("route" to event.route))
        is OnDeviceArbiterEvent.Won -> trace(id, "device_arbiter_won", "info", mapOf("route" to event.route, "reason" to event.reason))
        is OnDeviceArbiterEvent.Lost -> trace(id, "device_arbiter_lost", "warn", mapOf("route" to event.route, "reason" to event.reason))
        is OnDeviceArbiterEvent.Pending -> trace(id, "device_arbiter_pending", "info", mapOf("route" to event.route, "reason" to "llm_pending"))
    }
})
