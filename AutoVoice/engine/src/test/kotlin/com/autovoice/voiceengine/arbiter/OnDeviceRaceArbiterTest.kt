package com.autovoice.voiceengine.arbiter
import com.autovoice.voiceengine.api.arbiter.DecisionSink

import com.autovoice.voicecore.DecisionEntry
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.NluResult
import com.autovoice.voicecore.SlotValue
import com.autovoice.voicecore.TextReply
import com.autovoice.voiceengine.api.EngineResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * All arbitration timing is driven by the test scheduler. The arbiter's deadlines read the same
 * virtual clock as the actor dispatcher, so the production windows can be used without real waits.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OnDeviceRaceArbiterTest {
    @Test
    fun invalidCommandsAndTruncatedExitWaitUntilDeadlineAndEmitOnlyOnce() = runTest {
        for ((input, expected) in listOf(
            nlu(windowIntent().copy(intent = "tilt")) to Intent.unknown("window"),
            nlu(exitIntent().copy(intent = "enter_chat")) to Intent.unknown("conversation"),
            nlu(windowIntent().copy(confidence = Double.NaN)) to Intent.unknown("window"),
            nlu(exitIntent(), " 退出 ") to exitIntent(),
            nlu(normalIntent()) to normalIntent(),
        )) {
            harness().use { h ->
                h.arbiter.submitLocal("turn-1", input)
                h.scheduler.runCurrent()
                h.scheduler.advanceTimeBy(CLOUD_WAIT_MS - 1)
                h.scheduler.runCurrent()
                assertTrue(h.outputs.isEmpty())
                h.scheduler.advanceTimeBy(1)
                h.scheduler.runCurrent()
                assertEquals(expected, (h.winner() as EngineResult.Local).nlu.intent)
                h.arbiter.submitCloud("turn-1", TextReply("late"))
                h.scheduler.runCurrent()
                assertEquals(1, h.outputs.filterIsInstance<ArbitrationOutput.Winner>().size)
                assertEquals("cloud_timeout_use_local", h.decisions.single().reason)
            }
        }
    }

    @Test fun lateCloudAfterLocalWin() = runTest {
        harness().use { h ->
            h.arbiter.submitLocal("turn-1", nlu(windowIntent()))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Local)
            h.scheduler.advanceTimeBy(CLOUD_WAIT_MS + 1)
            repeat(2) { h.arbiter.submitCloud("turn-1", TextReply("今天十五号，杭州明天有小雨")) }
            h.scheduler.runCurrent()
            assertEquals(1, h.outputs.filterIsInstance<ArbitrationOutput.Winner>().size)
            assertEquals(1, h.decisions.size)
        }
    }

    private fun normalIntent() = Intent(
        schemaVersion = "1.0", domain = "vehicle", intent = "power_on",
        slots = emptyMap(), confidence = 1.0, source = "rule.nlu",
    )

    private fun windowIntent() = Intent(
        schemaVersion = "1.0", domain = "window", intent = "power_on",
        slots = emptyMap(), confidence = 1.0, source = "rule.nlu",
    )

    private fun exitIntent() = Intent(
        schemaVersion = "1.0", domain = "conversation", intent = "exit_dialogue",
        slots = emptyMap(), confidence = 1.0, source = "rule.nlu",
    )

    private fun nlu(intent: Intent, text: String? = null) = NluResult(intent, text)

    private class Harness(
        val arbiter: OnDeviceRaceArbiter,
        val scheduler: TestCoroutineScheduler,
        val outputs: MutableList<ArbitrationOutput>,
        val events: MutableList<OnDeviceArbiterEvent>,
        val decisions: MutableList<DecisionEntry>,
        val failures: MutableList<Throwable>,
    ) : AutoCloseable {
        fun winner(index: Int = 0): EngineResult = (outputs[index] as ArbitrationOutput.Winner).value

        override fun close() = arbiter.close()
    }

    /**
     * Builds an arbiter whose actor and deadline clock both run on the `runTest` virtual scheduler.
     * `clock` (the wall-clock stamp recorded with decisions) is virtualized as well for determinism.
     */
    private fun TestScope.harness(
        cloudWaitMs: Long = CLOUD_WAIT_MS,
        emissionLedger: SemanticEmissionLedger = SemanticEmissionLedger(),
        sink: DecisionSink? = null,
        onEvent: ((OnDeviceArbiterEvent) -> Unit)? = null,
        onTurnEvent: (String, OnDeviceArbiterEvent) -> Unit = { _, _ -> },
        onPipelineFailure: ((Throwable) -> Unit)? = null,
        open: Boolean = true,
        turnId: String = "turn-1",
    ): Harness {
        val outputs = mutableListOf<ArbitrationOutput>()
        val events = mutableListOf<OnDeviceArbiterEvent>()
        val decisions = mutableListOf<DecisionEntry>()
        val failures = mutableListOf<Throwable>()
        val arbiter = OnDeviceRaceArbiter(
            cloudWaitMs = cloudWaitMs,
            clock = { testScheduler.currentTime },
            sink = sink ?: DecisionSink { decisions += it },
            onEvent = onEvent ?: { events += it },
            onTurnEvent = onTurnEvent,
            emissionLedger = emissionLedger,
            onPipelineFailure = onPipelineFailure ?: { failures += it },
            dispatcher = StandardTestDispatcher(testScheduler),
            monotonicMs = { testScheduler.currentTime },
        )
        if (open) arbiter.openTurn(turnId) { outputs += it }
        return Harness(arbiter, testScheduler, outputs, events, decisions, failures)
    }

    @Test
    fun validatedCommandWinsWithoutEchoingMixedTranscript() = runTest {
        harness().use { h ->
            h.arbiter.submitLocal(
                "turn-1",
                nlu(windowIntent(), "打开车窗再说说种族歧视"),
                LocalAdmission.IMMEDIATE,
            )
            h.scheduler.runCurrent()
            val command = (h.winner() as EngineResult.Local).nlu
            assertEquals(windowIntent(), command.intent)
            assertNull(command.recognizedText)

            h.arbiter.submitCloud("turn-1", TextReply("late"))
            h.scheduler.runCurrent()
            assertEquals(ArbitrationOutput.AlreadyOutput, h.outputs.last())
        }
    }

    @Test
    fun malformedHardCommandCannotWinBeforeCloud() = runTest {
        harness(cloudWaitMs = CLOUD_WAIT_MS).use { h ->
            val invalid = windowIntent().copy(slots = mapOf("zone" to SlotValue.EnumValue("driver")))
            h.arbiter.submitLocal("turn-1", nlu(invalid))
            h.arbiter.submitCloud("turn-1", TextReply("请重说"))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Cloud)
            assertEquals(1, h.decisions.size)
        }
    }

    @Test
    fun `cloud semantic enters FIFO immediately and wins`() = runTest {
        harness().use { h ->
            h.arbiter.submitCloud("turn-1", TextReply("hi"))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Cloud)
            assertEquals("cloud_won", h.decisions.single().reason)
            assertEquals(
                listOf(
                    OnDeviceArbiterEvent.Received("cloud"),
                    OnDeviceArbiterEvent.Won("cloud", "priority"),
                ),
                h.events,
            )
        }
    }

    @Test
    fun `late event remains attributed to the submitting turn`() = runTest {
        val tagged = mutableListOf<Pair<String, OnDeviceArbiterEvent>>()
        harness(open = false, onTurnEvent = { id, event -> tagged += id to event }).use { h ->
            h.arbiter.openTurn("old") { h.outputs += it }
            h.arbiter.submitCloud("old", TextReply("old reply"))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Cloud)

            h.arbiter.openTurn("new") { h.outputs += it }
            h.arbiter.submitLocal("old", nlu(windowIntent()))
            h.scheduler.runCurrent()
            assertTrue(h.outputs.last() is ArbitrationOutput.AlreadyOutput)
            assertEquals("old", tagged.last().first)
            assertEquals(OnDeviceArbiterEvent.Lost("local", "cloud_already_won"), tagged.last().second)
        }
    }

    @Test
    fun `observer failures do not kill arbitration or block winner delivery`() = runTest {
        val failures = mutableListOf<Throwable>()
        harness(
            sink = DecisionSink { error("decision sink failed") },
            onEvent = { error("event sink failed") },
            onPipelineFailure = failures::add,
        ).use { h ->
            h.arbiter.submitCloud("turn-1", TextReply("first"))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Cloud)

            h.arbiter.openTurn("turn-2") { h.outputs += it }
            h.arbiter.submitCloud("turn-2", TextReply("second"))
            h.scheduler.runCurrent()
            assertTrue(h.outputs.last() is ArbitrationOutput.Winner)
            assertTrue(failures.size >= 4)
        }
    }

    @Test
    fun `cloud arriving at cloudWaitMs minus one wins over a held local`() = runTest {
        harness(cloudWaitMs = CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitLocal("turn-1", nlu(normalIntent()))
            h.scheduler.runCurrent()

            h.scheduler.advanceTimeBy(CLOUD_WAIT_MS - 1)
            h.scheduler.runCurrent()
            assertTrue(h.outputs.isEmpty())

            h.arbiter.submitCloud("turn-1", TextReply("in time"))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Cloud)
            assertEquals("cloud_won", h.decisions.single().reason)

            h.scheduler.advanceTimeBy(60_000)
            h.scheduler.runCurrent()
            assertEquals(1, h.outputs.size)
            assertEquals(1, h.decisions.size)
            assertEquals(
                listOf(
                    OnDeviceArbiterEvent.Received("cloud"),
                    OnDeviceArbiterEvent.Won("cloud", "priority"),
                ),
                h.events,
            )
        }
    }

    @Test
    fun `cloud enqueued at exact cloudWaitMs wins before the timeout is processed`() = runTest {
        harness(cloudWaitMs = CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitLocal("turn-1", nlu(normalIntent()))
            h.scheduler.runCurrent()

            h.scheduler.advanceTimeBy(CLOUD_WAIT_MS)
            assertTrue(h.outputs.isEmpty())

            h.arbiter.submitCloud("turn-1", TextReply("at the boundary"))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Cloud)
            assertEquals("cloud_won", h.decisions.single().reason)

            h.scheduler.advanceUntilIdle()
            assertEquals(1, h.outputs.size)
            assertEquals(
                listOf(
                    OnDeviceArbiterEvent.Received("cloud"),
                    OnDeviceArbiterEvent.Won("cloud", "priority"),
                ),
                h.events,
            )
        }
    }

    @Test
    fun `cloud arriving at cloudWaitMs plus one is too late for a held local`() = runTest {
        harness(cloudWaitMs = CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitLocal("turn-1", nlu(normalIntent()))
            h.scheduler.runCurrent()

            h.scheduler.advanceTimeBy(CLOUD_WAIT_MS)
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Local)
            assertEquals("cloud_timeout_use_local", h.decisions.single().reason)
            assertEquals(CLOUD_WAIT_MS, h.decisions.single().timestampMs)

            h.scheduler.advanceTimeBy(1)
            h.arbiter.submitCloud("turn-1", TextReply("too late"))
            h.scheduler.runCurrent()
            assertEquals(ArbitrationOutput.AlreadyOutput, h.outputs.last())
            assertEquals(1, h.decisions.size)
        }
    }

    @Test
    fun `pending arriving at the local timeout instant cancels held local without delayed release`() = runTest {
        harness(cloudWaitMs = ALT_CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitLocal("turn-1", nlu(normalIntent()))
            h.scheduler.runCurrent()

            h.scheduler.advanceTimeBy(ALT_CLOUD_WAIT_MS)
            assertTrue(h.outputs.isEmpty())

            h.arbiter.submitPending("turn-1")
            h.scheduler.runCurrent()
            assertTrue(h.outputs.isEmpty())
            assertEquals(listOf(OnDeviceArbiterEvent.Pending("cloud")), h.events)

            h.scheduler.advanceTimeBy(120_000)
            h.scheduler.runCurrent()
            assertTrue(h.outputs.isEmpty())
            assertTrue(h.decisions.isEmpty())
            assertEquals(listOf(OnDeviceArbiterEvent.Pending("cloud")), h.events)
        }
    }

    @Test
    fun `pending before the deadline cancels held local and cloud win emits no late local events`() = runTest {
        harness(cloudWaitMs = ALT_CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitLocal("turn-1", nlu(normalIntent()))
            h.scheduler.runCurrent()

            h.scheduler.advanceTimeBy(1_000)
            h.scheduler.runCurrent()
            h.arbiter.submitPending("turn-1")
            h.scheduler.runCurrent()

            // Passing the original deadline must not release the held local.
            h.scheduler.advanceTimeBy(ALT_CLOUD_WAIT_MS)
            h.scheduler.runCurrent()
            assertTrue(h.outputs.isEmpty())

            h.arbiter.submitCloud("turn-1", TextReply("cloud answer"))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Cloud)
            assertEquals("cloud_won", h.decisions.single().reason)

            // Even far past 50s, no delayed local release or lost event is emitted.
            h.scheduler.advanceTimeBy(120_000)
            h.scheduler.runCurrent()
            assertEquals(1, h.outputs.size)
            assertEquals(1, h.decisions.size)
            assertEquals(
                listOf(
                    OnDeviceArbiterEvent.Pending("cloud"),
                    OnDeviceArbiterEvent.Received("cloud"),
                    OnDeviceArbiterEvent.Won("cloud", "priority"),
                ),
                h.events,
            )
        }
    }

    @Test
    fun `ordinary local arriving after pending is not scheduled for delayed release`() = runTest {
        harness(cloudWaitMs = ALT_CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitPending("turn-1")
            h.scheduler.runCurrent()

            h.arbiter.submitLocal("turn-1", nlu(normalIntent()))
            h.scheduler.runCurrent()

            h.scheduler.advanceTimeBy(120_000)
            h.scheduler.runCurrent()
            assertTrue(h.outputs.isEmpty())
            assertTrue(h.decisions.isEmpty())
            assertEquals(listOf(OnDeviceArbiterEvent.Pending("cloud")), h.events)

            h.arbiter.submitCloud("turn-1", TextReply("cloud answer"))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Cloud)
            assertEquals(1, h.decisions.size)
        }
    }

    @Test
    fun `high priority local command enqueued with cloud at the same instant follows FIFO`() = runTest {
        harness(cloudWaitMs = ALT_CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitLocal("turn-1", nlu(windowIntent(), "打开车窗"))
            h.arbiter.submitCloud("turn-1", TextReply("打开车窗"))
            h.scheduler.runCurrent()

            assertEquals(windowIntent(), (h.winner() as EngineResult.Local).nlu.intent)
            assertEquals("local_command_won", h.decisions.single().reason)
            assertEquals(
                listOf(
                    OnDeviceArbiterEvent.Received("local"),
                    OnDeviceArbiterEvent.Won("local", "local_command"),
                    OnDeviceArbiterEvent.Received("cloud"),
                    OnDeviceArbiterEvent.Lost("cloud", "command_already_won"),
                ),
                h.events,
            )
            assertEquals(ArbitrationOutput.AlreadyOutput, h.outputs.last())
        }
    }

    @Test
    fun `cloud enqueued before a high priority local command at the same instant wins FIFO`() = runTest {
        harness(cloudWaitMs = ALT_CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitCloud("turn-1", TextReply("cloud first"))
            h.arbiter.submitLocal("turn-1", nlu(windowIntent(), "打开车窗"))
            h.scheduler.runCurrent()

            assertTrue(h.winner() is EngineResult.Cloud)
            assertEquals("cloud_won", h.decisions.single().reason)
            assertEquals(OnDeviceArbiterEvent.Lost("local", "cloud_already_won"), h.events.last())
            assertEquals(ArbitrationOutput.AlreadyOutput, h.outputs.last())
        }
    }

    @Test
    fun `duplicate recordId output is blocked by the emission ledger across arbiter instances`() = runTest {
        val ledger = SemanticEmissionLedger()
        val recordId = "record-duplicate"

        harness(emissionLedger = ledger, turnId = recordId).use { first ->
            first.arbiter.submitCloud(recordId, TextReply("first"))
            first.scheduler.runCurrent()
            assertTrue(first.winner() is EngineResult.Cloud)
            assertEquals(1, first.decisions.size)
        }

        harness(emissionLedger = ledger, turnId = recordId).use { second ->
            second.arbiter.submitCloud(recordId, TextReply("duplicate"))
            second.scheduler.runCurrent()

            assertEquals(listOf(ArbitrationOutput.AlreadyOutput), second.outputs)
            assertTrue(second.decisions.isEmpty())
            assertEquals(
                listOf(
                    OnDeviceArbiterEvent.Received("cloud"),
                    OnDeviceArbiterEvent.Lost("cloud", "turn_already_output"),
                ),
                second.events,
            )
        }
    }

    @Test
    fun `local candidate for an already emitted recordId is rejected by the emission ledger`() = runTest {
        val ledger = SemanticEmissionLedger()
        val recordId = "record-already-emitted"
        assertEquals(SemanticEmissionResult.ACCEPTED, ledger.tryEmit(recordId))

        harness(emissionLedger = ledger, turnId = recordId).use { h ->
            h.arbiter.submitLocal(recordId, nlu(windowIntent(), "打开车窗"))
            h.scheduler.runCurrent()

            assertEquals(listOf(ArbitrationOutput.AlreadyOutput), h.outputs)
            assertTrue(h.decisions.isEmpty())
            assertEquals(
                listOf(
                    OnDeviceArbiterEvent.Received("local"),
                    OnDeviceArbiterEvent.Lost("local", "turn_already_output"),
                ),
                h.events,
            )
        }
    }

    @Test
    fun `ordinary local stays outside FIFO until cloud window opens`() = runTest {
        harness(cloudWaitMs = CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitLocal("turn-1", nlu(normalIntent()))
            h.scheduler.runCurrent()
            assertTrue(h.outputs.isEmpty())

            h.scheduler.advanceTimeBy(CLOUD_WAIT_MS - 1)
            h.scheduler.runCurrent()
            assertTrue(h.outputs.isEmpty())

            h.scheduler.advanceTimeBy(1)
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Local)
            assertEquals("cloud_timeout_use_local", h.decisions.single().reason)
            assertEquals(OnDeviceArbiterEvent.Won("local", "cloud_timeout"), h.events[1])
        }
    }

    @Test
    fun `cloud always wins when it arrives before held local is released`() = runTest {
        harness(cloudWaitMs = CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitLocal("turn-1", nlu(normalIntent()))
            h.scheduler.runCurrent()
            h.scheduler.advanceTimeBy(1_000)
            h.scheduler.runCurrent()
            assertTrue(h.outputs.isEmpty())

            h.arbiter.submitCloud("turn-1", TextReply("cloud"))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Cloud)
            assertEquals("cloud_won", h.decisions.single().reason)
        }
    }

    @Test
    fun `cloud after original deadline still wins when no local has entered FIFO`() = runTest {
        harness(cloudWaitMs = CLOUD_WAIT_MS).use { h ->
            h.scheduler.advanceTimeBy(CLOUD_WAIT_MS + 1)
            h.scheduler.runCurrent()

            h.arbiter.submitCloud("turn-1", TextReply("late cloud"))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Cloud)

            h.arbiter.submitLocal("turn-1", nlu(normalIntent()))
            h.scheduler.runCurrent()
            assertEquals(ArbitrationOutput.AlreadyOutput, h.outputs.last())
            assertEquals(1, h.decisions.size)
        }
    }

    @Test
    fun `window command enters FIFO immediately`() = runTest {
        harness(cloudWaitMs = ALT_CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitLocal("turn-1", nlu(windowIntent(), "打开车窗"))
            h.scheduler.runCurrent()
            val local = (h.winner() as EngineResult.Local).nlu
            assertEquals("打开车窗", local.recognizedText)
            assertEquals("local_command_won", h.decisions.single().reason)
        }
    }

    @Test
    fun truncatedExitWaitsForCloudAndFullStopWinsImmediately() = runTest {
        harness(cloudWaitMs = ALT_CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitLocal("turn-1", nlu(exitIntent(), "退出"))
            h.arbiter.submitCloud("turn-1", TextReply("正在结束导航"))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Cloud)
        }
        harness(cloudWaitMs = ALT_CLOUD_WAIT_MS).use { h ->
            val stop = exitIntent().copy(domain = "navigation", intent = "stop_navigation")
            h.arbiter.submitLocal("turn-1", nlu(stop, "停止导航"))
            h.scheduler.runCurrent()
            assertEquals(stop, (h.winner() as EngineResult.Local).nlu.intent)
        }
    }

    @Test
    fun shortExitStillWorksWhenCloudIsUnavailable() = runTest {
        harness(cloudWaitMs = ALT_CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitLocal("turn-1", nlu(exitIntent(), "退出"))
            h.scheduler.runCurrent()
            assertTrue(h.outputs.isEmpty())

            h.arbiter.submitCloudUnavailable("turn-1", "offline")
            h.scheduler.runCurrent()
            assertEquals(exitIntent(), (h.winner() as EngineResult.Local).nlu.intent)
        }
    }

    @Test
    fun localDialogueExitEntersFifoImmediately() = runTest {
        harness(cloudWaitMs = ALT_CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitLocal("turn-1", nlu(exitIntent(), "退出对话"))
            h.scheduler.runCurrent()
            assertEquals(exitIntent(), (h.winner() as EngineResult.Local).nlu.intent)
            assertEquals("local_command_won", h.decisions.single().reason)
            assertEquals(OnDeviceArbiterEvent.Won("local", "local_command"), h.events[1])
        }
    }

    @Test
    fun `ready FIFO is first in first win`() = runTest {
        harness().use { h ->
            h.arbiter.submitCloud("turn-1", TextReply("cloud first"))
            h.arbiter.submitLocal("turn-1", nlu(windowIntent()))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Cloud)
            assertEquals(ArbitrationOutput.AlreadyOutput, h.outputs.last())
            assertEquals(
                listOf(
                    OnDeviceArbiterEvent.Received("cloud"),
                    OnDeviceArbiterEvent.Won("cloud", "priority"),
                    OnDeviceArbiterEvent.Received("local"),
                    OnDeviceArbiterEvent.Lost("local", "cloud_already_won"),
                ),
                h.events,
            )
        }
    }

    @Test
    fun `local window first in FIFO blocks later cloud`() = runTest {
        harness().use { h ->
            h.arbiter.submitLocal("turn-1", nlu(windowIntent()))
            h.arbiter.submitCloud("turn-1", TextReply("cloud later"))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Local)
            assertEquals(ArbitrationOutput.AlreadyOutput, h.outputs.last())
            assertEquals("command_already_won", (h.events.last() as OnDeviceArbiterEvent.Lost).reason)
        }
    }

    @Test
    fun `window arriving after cloud deadline uses fallback reason`() = runTest {
        harness(cloudWaitMs = CLOUD_WAIT_MS).use { h ->
            h.scheduler.advanceTimeBy(CLOUD_WAIT_MS + 1)
            h.scheduler.runCurrent()
            h.arbiter.submitLocal("turn-1", nlu(windowIntent()))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Local)
            assertEquals("cloud_timeout_use_local", h.decisions.single().reason)
            assertEquals(OnDeviceArbiterEvent.Won("local", "cloud_timeout"), h.events[1])
        }
    }

    @Test
    fun `unknown local waits for cloud and wins on timeout when no cloud arrives`() = runTest {
        harness(cloudWaitMs = CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitLocal("turn-1", nlu(Intent.unknown("rule.nlu")))
            h.scheduler.runCurrent()
            assertTrue(h.outputs.isEmpty())

            h.scheduler.advanceTimeBy(CLOUD_WAIT_MS - 1)
            h.scheduler.runCurrent()
            assertTrue(h.outputs.isEmpty())

            h.scheduler.advanceTimeBy(1)
            h.scheduler.runCurrent()
            val winner = h.winner() as EngineResult.Local
            assertTrue(winner.nlu.intent.isUnknown())
            assertEquals("cloud_timeout_use_local", h.decisions.single().reason)
            assertEquals(OnDeviceArbiterEvent.Won("local", "cloud_timeout"), h.events[1])
        }
    }

    @Test
    fun `unknown local wins immediately when cloud is unavailable`() = runTest {
        harness(cloudWaitMs = CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitLocal("turn-1", nlu(Intent.unknown("rule.nlu")))
            h.scheduler.runCurrent()
            assertTrue(h.outputs.isEmpty())

            h.arbiter.submitCloudUnavailable("turn-1", "cloud_unreachable")
            h.scheduler.runCurrent()
            val winner = h.winner() as EngineResult.Local
            assertTrue(winner.nlu.intent.isUnknown())
            assertEquals("cloud_unreachable", h.decisions.single().reason)
        }
    }

    @Test
    fun `pending never delays an immediate window command`() = runTest {
        harness(cloudWaitMs = ALT_CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitPending("turn-1")
            h.scheduler.runCurrent()
            h.arbiter.submitLocal("turn-1", nlu(windowIntent()))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Local)
            assertEquals("local_command_won", h.decisions.single().reason)
        }
    }

    @Test
    fun `same turn cannot emit twice`() = runTest {
        harness().use { h ->
            h.arbiter.submitCloud("turn-1", TextReply("first"))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Cloud)

            h.arbiter.submitCloud("turn-1", TextReply("second"))
            h.scheduler.runCurrent()
            assertEquals(ArbitrationOutput.AlreadyOutput, h.outputs.last())

            h.arbiter.submitLocal("turn-1", nlu(windowIntent()))
            h.scheduler.runCurrent()
            assertEquals(ArbitrationOutput.AlreadyOutput, h.outputs.last())

            assertEquals(3, h.outputs.size)
            assertEquals(1, h.decisions.size)
        }
    }

    @Test
    fun `no candidate produces no synthetic both-failed decision`() = runTest {
        harness(cloudWaitMs = CLOUD_WAIT_MS).use { h ->
            h.scheduler.advanceUntilIdle()
            assertTrue(h.outputs.isEmpty())
            assertTrue(h.decisions.isEmpty())
        }
    }

    @Test
    fun `cloud unavailable releases held local immediately`() = runTest {
        harness(cloudWaitMs = CLOUD_WAIT_MS).use { h ->
            h.arbiter.submitLocal("turn-1", nlu(normalIntent()))
            h.scheduler.runCurrent()
            assertTrue(h.outputs.isEmpty())

            h.arbiter.submitCloudUnavailable("turn-1", "cloud_request_failed")
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Local)
            assertEquals("cloud_request_failed", h.decisions.single().reason)
        }
    }

    @Test
    fun `arbiter never asks which turn is current`() = runTest {
        harness(open = false).use { h ->
            h.arbiter.openTurn("old-turn") { h.outputs += it }
            h.arbiter.openTurn("new-turn") { h.outputs += it }
            h.arbiter.submitCloud("old-turn", TextReply("old but valid to arbiter"))
            h.scheduler.runCurrent()
            assertTrue(h.winner() is EngineResult.Cloud)
            assertEquals("old-turn", h.decisions.single().utteranceId)
        }
    }

    @Test
    fun `submissions after close are ignored without throwing`() = runTest {
        val failures = mutableListOf<Throwable>()
        val arbiter = OnDeviceRaceArbiter(
            sink = DecisionSink {},
            onPipelineFailure = failures::add,
            dispatcher = StandardTestDispatcher(testScheduler),
            monotonicMs = { testScheduler.currentTime },
        )
        arbiter.close()
        arbiter.openTurn("turn-after-close") {}
        arbiter.submitCloud("turn-after-close", TextReply("late"))
        arbiter.submitLocal("turn-after-close", nlu(normalIntent()))
        arbiter.submitPending("turn-after-close")
        arbiter.submitCloudUnavailable("turn-after-close", "closed")
        testScheduler.runCurrent()
        assertTrue(failures.isEmpty())
    }

    private companion object {
        /** Production defaults; tests never shrink these windows. */
        const val CLOUD_WAIT_MS = 2_000L
        const val ALT_CLOUD_WAIT_MS = 3_000L
    }
}
