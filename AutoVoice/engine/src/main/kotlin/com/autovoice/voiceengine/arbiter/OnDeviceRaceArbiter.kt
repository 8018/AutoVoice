package com.autovoice.voiceengine.arbiter
import com.autovoice.voiceengine.api.arbiter.DecisionSink

import com.autovoice.voiceengine.api.EngineResult

import com.autovoice.voicecore.DecisionEntry
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.NluResult
import com.autovoice.safety.ContentRules
import com.autovoice.voicecore.DeviceCandidate
import com.autovoice.voicecore.Reply
import java.util.LinkedHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

sealed class OnDeviceArbiterEvent {
    data class Received(val route: String) : OnDeviceArbiterEvent()
    data class Won(val route: String, val reason: String) : OnDeviceArbiterEvent()
    data class Lost(val route: String, val reason: String) : OnDeviceArbiterEvent()
    data class Pending(val route: String) : OnDeviceArbiterEvent()
}

/** Output from the long-lived arbitration pipeline. Rejections do not close a turn. */
sealed interface ArbitrationOutput {
    data class Winner(val value: EngineResult) : ArbitrationOutput
    data object Exhausted : ArbitrationOutput
    data object AlreadyOutput : ArbitrationOutput
}

/** Why a local semantic is allowed to enter the ready FIFO. */
enum class LocalAdmission {
    /** Normal local semantics wait outside the queue until the cloud preference window opens. */
    WAIT_FOR_CLOUD,

    /** There is no usable cloud route; enqueue immediately with the supplied decision reason. */
    IMMEDIATE,
}

/**
 * Long-lived, Handler-style on-device arbitration pipeline.
 *
 * Producers only submit messages. A single consumer serializes admission, FIFO dispatch, the
 * per-turn single-output ledger and event ordering. The arbiter deliberately does not know which
 * turn is current and has no per-call/round lifecycle. Dialogue validity is checked downstream.
 *
 * The ready queue contains only eligible semantics: cloud and local hard-rule commands enter
 * immediately; ordinary local semantics are held before the queue until the cloud window opens;
 * cloud pending cancels the local fallback wait without scheduling any delayed release, and
 * winning or exhaustion clears any held local and cancels its timer immediately.
 *
 * The actor dispatcher and monotonic clock are injectable; their defaults preserve the production
 * behavior while tests can run the arbitration timeline on a virtual scheduler.
 */
class OnDeviceRaceArbiter(
    private val cloudWaitMs: Long = 2_000,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sink: DecisionSink,
    private val onEvent: (OnDeviceArbiterEvent) -> Unit = {},
    private val onTurnEvent: (String, OnDeviceArbiterEvent) -> Unit = { _, _ -> },
    private val emissionLedger: SemanticEmissionLedger = SemanticEmissionLedger(),
    retainedTurns: Int = 64,
    private val onPipelineFailure: (Throwable) -> Unit = {},
    // Defaults preserve the production actor thread and deadline clock; tests inject virtual time.
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : SemanticArbitration {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val inbox = Channel<Message>(INBOX_CAPACITY)
    private val states = LinkedHashMap<String, TurnState>()
    private val retainedTurns = retainedTurns.also { require(it > 0) }
    private val actor: Job = scope.launch { consume() }

    private sealed interface Message {
        data class Open(val turnId: String, val select: (EngineResult) -> EngineResult?, val output: (ArbitrationOutput) -> Unit) : Message
        data class Cloud(val turnId: String, val reply: Reply) : Message
        data class Local(
            val turnId: String,
            val nlu: NluResult,
            val admission: LocalAdmission,
            val immediateReason: String,
        ) : Message

        data class Pending(val turnId: String) : Message
        data class CloudUnavailable(val turnId: String, val reason: String) : Message
        data class ReleaseLocal(val turnId: String, val generation: Long) : Message
    }

    private enum class Route(val wire: String) { CLOUD("cloud"), LOCAL("local") }

    private sealed interface ReadyCandidate {
        val turnId: String
        val route: Route

        data class CloudCandidate(override val turnId: String, val reply: Reply) : ReadyCandidate {
            override val route = Route.CLOUD
        }

        data class LocalCandidate(
            override val turnId: String,
            val nlu: NluResult,
            val directLocal: Boolean,
            val decisionReason: String,
        ) : ReadyCandidate {
            override val route = Route.LOCAL
        }
    }

    private data class HeldLocal(val nlu: NluResult)

    private data class TurnState(
        var cloudDeadlineMs: Long,
        var generation: Long = 0,
        var cloudPending: Boolean = false,
        var releaseJob: Job? = null,
        val rejected: MutableSet<Route> = mutableSetOf(),
        var exhausted: Boolean = false,
        var heldLocal: HeldLocal? = null,
        var select: (EngineResult) -> EngineResult? = { it },
        var output: (ArbitrationOutput) -> Unit = {},
        var winner: Route? = null,
        var immediateLocalReason: String? = null,
    ) {
        fun clearHeldLocal() {
            heldLocal = null
            generation += 1
            releaseJob?.cancel()
            releaseJob = null
        }
    }

    /** Registers the result listener and starts the cloud-preference window for a turn. */
    override fun openTurn(turnId: String, select: (EngineResult) -> EngineResult?, output: (ArbitrationOutput) -> Unit) {
        enqueue(Message.Open(turnId, select, output))
    }

    override fun submitCloud(turnId: String, reply: Reply) {
        enqueue(Message.Cloud(turnId, reply))
    }

    override fun submitLocal(
        turnId: String,
        nlu: NluResult,
        admission: LocalAdmission,
        immediateReason: String,
    ) {
        if (turnId.isBlank()) return
        // Only the command grammar has migrated. Other local engines retain their waiting policy.
        val intent = nlu.intent
        val normalized = if (intent.isUnknown() || intent.isNavigationStop() || intent.domain == "window" || intent.domain == "conversation") {
            when (val result = DeviceCandidate.from(turnId, intent).result) {
                is DeviceCandidate.Action -> nlu.copy(intent = result.intent,
                    recognizedText = nlu.recognizedText?.takeIf { ContentRules.classify(it) == null })
                is DeviceCandidate.Error -> nlu.copy(intent = Intent.unknown(intent.domain))
                DeviceCandidate.Miss -> nlu
            }
        } else nlu
        enqueue(Message.Local(turnId, normalized, admission, immediateReason))
    }

    override fun submitPending(turnId: String) {
        enqueue(Message.Pending(turnId))
    }

    /** Releases a held/future local semantic immediately because the cloud route cannot answer. */
    override fun submitCloudUnavailable(turnId: String, reason: String) {
        enqueue(Message.CloudUnavailable(turnId, reason))
    }

    private fun enqueue(message: Message) {
        val result = inbox.trySend(message)
        if (result.isSuccess || result.isClosed) return
        reportFailure(
            result.exceptionOrNull()
                ?: IllegalStateException("on-device arbitration inbox full (capacity=$INBOX_CAPACITY)"),
        )
    }

    private suspend fun consume() {
        for (message in inbox) {
            try {
                when (message) {
                    is Message.Open -> onOpen(message)
                    is Message.Cloud -> dispatch(ReadyCandidate.CloudCandidate(message.turnId, message.reply))
                    is Message.Local -> onLocal(message)
                    is Message.Pending -> onPending(message.turnId)
                    is Message.CloudUnavailable -> onCloudUnavailable(message)
                    is Message.ReleaseLocal -> onReleaseLocal(message)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                reportFailure(failure)
            }
        }
    }

    private fun onOpen(message: Message.Open) {
        val now = monotonicMs()
        val state = states[message.turnId]
        if (state == null) {
            states[message.turnId] = TurnState(now + cloudWaitMs, select = message.select, output = message.output)
        } else {
            state.select = message.select
            state.output = message.output
        }
        trimStates()
    }

    private fun onLocal(message: Message.Local) {
        val now = monotonicMs()
        val state = stateFor(message.turnId, now)
        if (state.exhausted) return
        val immediateReason = state.immediateLocalReason
        // A closed vocabulary recognizer can truncate “退出导航” to “退出”.
        // Give the full cloud transcript the normal preference window in that case.
        val ambiguousExit = message.nlu.intent.isDialogueExit() && message.nlu.recognizedText?.trim() == "退出"
        val immediateLocal = message.nlu.intent.isImmediateLocalCommand() && !ambiguousExit
        val inCloudWindow = state.cloudPending || now < state.cloudDeadlineMs
        when {
            state.winner != null -> dispatch(
                ReadyCandidate.LocalCandidate(
                    message.turnId,
                    message.nlu,
                    directLocal = false,
                    decisionReason = immediateReason ?: message.immediateReason,
                ),
            )

            message.admission == LocalAdmission.IMMEDIATE || immediateReason != null -> dispatch(
                ReadyCandidate.LocalCandidate(
                    message.turnId,
                    message.nlu,
                    directLocal = false,
                    decisionReason = immediateReason ?: message.immediateReason,
                ),
            )

            immediateLocal -> dispatch(
                ReadyCandidate.LocalCandidate(
                    message.turnId,
                    message.nlu,
                    directLocal = inCloudWindow,
                    decisionReason = if (inCloudWindow) {
                        "local_command_won"
                    } else {
                        "cloud_timeout_use_local"
                    },
                ),
            )

            state.cloudPending -> Unit

            now >= state.cloudDeadlineMs -> dispatch(
                ReadyCandidate.LocalCandidate(
                    message.turnId,
                    message.nlu,
                    directLocal = false,
                    decisionReason = "cloud_timeout_use_local",
                ),
            )

            else -> {
                state.heldLocal = HeldLocal(message.nlu)
                scheduleRelease(message.turnId, state)
            }
        }
    }

    private fun onPending(turnId: String) {
        val now = monotonicMs()
        val state = stateFor(turnId, now)
        if (state.winner != null || state.exhausted) return
        emitEvent(turnId, OnDeviceArbiterEvent.Pending(Route.CLOUD.wire))
        state.cloudPending = true
        state.clearHeldLocal()
    }

    private fun onCloudUnavailable(message: Message.CloudUnavailable) {
        val state = stateFor(message.turnId, monotonicMs())
        if (state.winner != null || state.exhausted) return
        reject(state, Route.CLOUD)
        state.immediateLocalReason = message.reason
        val held = state.heldLocal ?: return
        state.clearHeldLocal()
        dispatch(
            ReadyCandidate.LocalCandidate(
                message.turnId,
                held.nlu,
                directLocal = false,
                decisionReason = message.reason,
            ),
        )
    }

    private fun onReleaseLocal(message: Message.ReleaseLocal) {
        val state = states[message.turnId] ?: return
        if (state.winner != null || state.exhausted || state.cloudPending) return
        if (message.generation != state.generation) return
        val held = state.heldLocal ?: return
        val remaining = state.cloudDeadlineMs - monotonicMs()
        if (remaining > 0) {
            scheduleRelease(message.turnId, state)
            return
        }
        state.clearHeldLocal()
        dispatch(
            ReadyCandidate.LocalCandidate(
                message.turnId,
                held.nlu,
                directLocal = false,
                decisionReason = "cloud_timeout_use_local",
            ),
        )
    }

    /** Single actor thread: queue order itself is the atomicity boundary. */
    private fun dispatch(candidate: ReadyCandidate) {
        val state = stateFor(candidate.turnId, monotonicMs())
        emitEvent(candidate.turnId, OnDeviceArbiterEvent.Received(candidate.route.wire))

        if (state.exhausted) return
        state.winner?.let { winner ->
            emitEvent(
                candidate.turnId,
                OnDeviceArbiterEvent.Lost(
                    candidate.route.wire,
                    if (winner == Route.CLOUD) "cloud_already_won" else "command_already_won",
                ),
            )
            emitOutput(state, ArbitrationOutput.AlreadyOutput)
            return
        }

        val proposed = when (candidate) {
            is ReadyCandidate.CloudCandidate -> EngineResult.Cloud(candidate.reply)
            is ReadyCandidate.LocalCandidate -> EngineResult.Local(candidate.nlu)
        }
        val selected = state.select(proposed)
        if (selected == null) {
            emitEvent(candidate.turnId, OnDeviceArbiterEvent.Lost(candidate.route.wire, "conflicting_command"))
            if (candidate.route == Route.CLOUD) {
                onCloudUnavailable(Message.CloudUnavailable(candidate.turnId, "conflicting_cloud_command"))
            } else {
                reject(state, Route.LOCAL)
            }
            return
        }
        if (emissionLedger.tryEmit(candidate.turnId) != SemanticEmissionResult.ACCEPTED) {
            emitEvent(candidate.turnId, OnDeviceArbiterEvent.Lost(candidate.route.wire, "turn_already_output"))
            emitOutput(state, ArbitrationOutput.AlreadyOutput)
            return
        }

        state.winner = candidate.route
        state.clearHeldLocal()
        when (candidate) {
            is ReadyCandidate.CloudCandidate -> {
                emitEvent(candidate.turnId, OnDeviceArbiterEvent.Won(Route.CLOUD.wire, "priority"))
                recordDecision(decision(candidate.turnId, Route.CLOUD.wire, "cloud_won"))
                emitOutput(state, ArbitrationOutput.Winner(selected))
            }

            is ReadyCandidate.LocalCandidate -> {
                val eventReason = when {
                    candidate.directLocal -> "local_command"
                    candidate.decisionReason == "cloud_timeout_use_local" -> "cloud_timeout"
                    else -> candidate.decisionReason
                }
                emitEvent(candidate.turnId, OnDeviceArbiterEvent.Won(Route.LOCAL.wire, eventReason))
                recordDecision(decision(candidate.turnId, Route.LOCAL.wire, candidate.decisionReason))
                emitOutput(state, ArbitrationOutput.Winner(selected))
            }
        }
    }

    private fun reject(state: TurnState, route: Route) {
        if (state.winner != null || state.exhausted) return
        state.rejected.add(route)
        if (state.rejected.size == Route.entries.size) {
            state.exhausted = true
            state.clearHeldLocal()
            emitOutput(state, ArbitrationOutput.Exhausted)
        }
    }

    private fun scheduleRelease(turnId: String, state: TurnState) {
        state.releaseJob?.cancel()
        val generation = ++state.generation
        val waitMs = (state.cloudDeadlineMs - monotonicMs()).coerceAtLeast(0)
        state.releaseJob = scope.launch {
            delay(waitMs)
            inbox.send(Message.ReleaseLocal(turnId, generation))
        }
    }

    private fun stateFor(turnId: String, now: Long): TurnState {
        states[turnId]?.let { return it }
        val created = TurnState(cloudDeadlineMs = now + cloudWaitMs)
        states[turnId] = created
        trimStates()
        return created
    }

    private fun trimStates() {
        while (states.size > retainedTurns) states.remove(states.keys.first())?.clearHeldLocal()
    }

    private fun emitEvent(turnId: String, event: OnDeviceArbiterEvent) {
        isolate { onTurnEvent(turnId, event) }
        isolate { onEvent(event) }
    }

    private fun recordDecision(entry: DecisionEntry) = isolate { sink.onDecision(entry) }

    private fun emitOutput(state: TurnState, output: ArbitrationOutput) = isolate { state.output(output) }

    private inline fun isolate(block: () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            reportFailure(failure)
        }
    }

    private fun reportFailure(failure: Throwable) {
        runCatching { onPipelineFailure(failure) }
    }

    private fun decision(turnId: String, route: String, reason: String): DecisionEntry =
        DecisionEntry("on-device", route, reason, turnId, clock())

    override fun close() {
        inbox.close()
        actor.cancel()
        scope.cancel()
    }

    private companion object {
        /** Control messages are low-volume; closed submissions are ignored and overflow reports via onPipelineFailure. */
        const val INBOX_CAPACITY = 256
    }
}
