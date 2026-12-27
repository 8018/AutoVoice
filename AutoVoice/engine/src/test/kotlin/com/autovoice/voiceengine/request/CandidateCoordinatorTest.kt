package com.autovoice.voiceengine.request

import com.autovoice.common.api.TurnWaitOwner
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import com.autovoice.voicecore.CloudConfig
import com.autovoice.voicecore.DecisionEntry
import com.autovoice.voicecore.DemoConfig
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.LocalConfig
import com.autovoice.voicecore.MockConfig
import com.autovoice.voicecore.TextReply
import com.autovoice.voicecore.VadConfig
import com.autovoice.voiceengine.api.arbiter.DecisionSink
import com.autovoice.voiceengine.arbiter.OnDeviceRaceArbiter
import com.autovoice.voiceengine.api.EngineResult
import com.autovoice.voicecore.session.CloudRequestFailedException
import com.autovoice.voicecore.session.CloudRunner
import com.autovoice.voicecore.session.CloudUnavailableException
import com.autovoice.voicecore.session.LocalChainRunner
import com.autovoice.voicecore.AsrResult
import com.autovoice.localcommandrules.LocalCommandRules
import com.autovoice.voiceengine.arbiter.OnDeviceArbiterEvent
import com.autovoice.voicecore.ActionReply
import com.autovoice.voiceengine.api.AsrEvent
import com.autovoice.voiceengine.api.RecognitionSource
import com.autovoice.voiceengine.CloudTextNluEngine
import com.autovoice.voiceengine.RecognitionGate
import com.autovoice.voiceengine.api.CaptureEvent
import com.autovoice.voiceengine.api.EngineCommandResult
import com.autovoice.voiceengine.api.EngineEvents
import com.autovoice.voiceengine.api.WakeEvent
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voiceengine.api.TextSubmission
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test

/** Candidate production tests. Dialogue lifecycle is deliberately tested in dialog/, not here. */
class CandidateCoordinatorTest {
    @Test
    fun `text admission binds the original request even when the response rewrites it`() = runBlocking {
        val outcomes = Channel<String>(Channel.UNLIMITED)
        val open = LocalCommandRules.strict("打开车窗")
        val c = CandidateCoordinator(
            cfg = cfg(), arbiter = OnDeviceRaceArbiter(sink = DecisionSink {}),
            local = LocalChainRunner { error("audio") }, cloud = CloudRunner { error("audio") },
            cloudText = CloudTextNluEngine { _, _ -> ActionReply(open, "已为您打开车窗", "打开车窗") },
            resultListener = ResultListener { id, _ -> outcomes.trySend("winner:$id") },
            onTextFailure = { id, _ -> outcomes.trySend("failed:$id") },
        )
        try {
            for ((id, text) in listOf("a" to "打开空调", "b" to "打开车窗")) {
                assertEquals(TextSubmission.ACCEPTED, c.reserveText(id, text))
                c.confirmTurn(id)
                assertTrue(c.commitText(id))
                assertEquals(if (id == "a") "failed:a" else "winner:b", withTimeout(2000) { outcomes.receive() })
            }
        } finally {
            c.close()
        }
    }

    @Test
    fun `completed producer retains its stream owner until another admission`() = runBlocking {
        val retired = AtomicInteger()
        val producer = CompletableDeferred<Job>()
        harness(
            local = LocalChainRunner { error("audio") },
            cloud = CloudRunner { error("audio") },
            cloudText = CloudTextNluEngine { _, _ ->
                val context = currentCoroutineContext()
                requireNotNull(context[TurnWaitOwner]).onRetired { retired.incrementAndGet() }
                producer.complete(context.job)
                TextReply("head")
            },
        ).use { h ->
            val c = h.coordinator
            assertEquals(TextSubmission.ACCEPTED, c.reserveText("a", "a"))
            c.confirmTurn("a")
            assertTrue(c.commitText("a"))
            withTimeout(1000) { producer.await().join() }
            assertTrue(h.awaitResult() is EngineResult.Cloud)
            c.beginCapture("vad")
            c.cancelCapture("vad")
            assertEquals(0, retired.get())
            c.beginCapture("b")
            c.confirmTurn("b")
            c.confirmTurn("b")
            assertEquals(1, retired.get())
        }
    }

    @Test
    fun `replacement during audio acceptance prevents a stale launch`() {
        val calls = AtomicInteger()
        harness(
            local = LocalChainRunner { intent() },
            cloud = CloudRunner { calls.incrementAndGet(); TextReply("late") },
            cloudText = CloudTextNluEngine { _, _ -> TextReply("ok") },
        ).use { h ->
            val c = h.coordinator
            c.beginCapture("voice")
            c.confirmTurn("voice")
            assertTrue(c.appendCloudSegment("voice", segment))
            assertEquals(TextSubmission.ACCEPTED, c.reserveText("new", "new"))
            assertTrue(c.submitTurn("voice", segment) { c.confirmTurn("new") })
            assertEquals(0, calls.get())
        }
    }

    @Test
    fun `one thousand interleaved admitted pairs release each cloud job and preserve next text`() = runBlocking {
        val starts = Channel<Pair<TurnWaitOwner, Job>>(2)
        val failures = AtomicInteger()
        val result = CompletableDeferred<String>()
        suspend fun hold(): Nothing {
            val context = currentCoroutineContext()
            starts.send(requireNotNull(context[TurnWaitOwner]) to context.job)
            awaitCancellation()
        }
        val c = CandidateCoordinator(cfg(), OnDeviceRaceArbiter(sink = DecisionSink {}),
            LocalChainRunner { Intent.unknown("test") },
            CloudRunner { hold() },
            resultListener = ResultListener { id, _ -> result.complete(id) },
            cloudText = CloudTextNluEngine { id, _ -> if (id == "next") TextReply("ok") else hold() },
            onTextFailure = { _, _ -> failures.incrementAndGet() })
        suspend fun replace(id: String) {
            val (owner, job) = withTimeout(1000) { starts.receive() }
            assertFalse(owner.isRetired)
            withTimeout(1000) {
                c.confirmTurn(id)
                job.join()
            }
            assertTrue(owner.isRetired && job.isCompleted)
        }
        try {
            repeat(1000) { index ->
                val text = "t$index"
                val voice = "v$index"
                assertEquals(TextSubmission.ACCEPTED, c.reserveText(text, text))
                if (index == 0) c.confirmTurn(text) else replace(text)
                assertTrue(c.commitText(text))
                c.beginCapture(voice)
                assertTrue(c.appendCloudSegment(voice, ByteArray(32000)))
                replace(voice)
                assertTrue(c.submitTurn(voice, byteArrayOf(1)))
            }
            assertEquals(TextSubmission.ACCEPTED, c.reserveText("next", "next"))
            replace("next")
            assertTrue(c.commitText("next"))
            assertEquals("next", withTimeout(1000) { result.await() })
            assertEquals(0, failures.get())
        } finally { c.close() }
    }

    @Test
    fun `formal replacement fences reserved and not yet launched text`() {
        val calls = AtomicInteger()
        val confirmations = mutableListOf<String>()
        lateinit var c: CandidateCoordinator
        c = CandidateCoordinator(cfg(), OnDeviceRaceArbiter(sink = DecisionSink {}),
            LocalChainRunner { error("audio") }, CloudRunner { error("audio") },
            cloudText = CloudTextNluEngine { _, _ -> calls.incrementAndGet(); TextReply("late") },
            onTurnConfirmed = confirmations::add,
            onTextInputFinalized = { c.confirmTurn("voice") })
        try {
            for (id in listOf("a", "b")) {
                assertEquals(TextSubmission.ACCEPTED, c.reserveText(id, id))
                c.confirmTurn(id)
                c.confirmTurn(id)
            }
            assertFalse(c.commitText("a"))
            c.beginCapture("voice")
            assertFalse(c.commitText("b"))
            c.confirmTurn("a")
            assertEquals(listOf("a", "b", "voice"), confirmations)
            assertEquals(0, calls.get())
            for (id in listOf("d", "e")) assertEquals(TextSubmission.ACCEPTED, c.reserveText(id, id))
        } finally { c.close() }
    }

    @Test
    fun `late cleanup after stop all and reopen preserves new input and the old finalized result`() = runBlocking {
        val gate = RecognitionGate()
        val cloudStarted = CompletableDeferred<Unit>()
        val cloudReply = CompletableDeferred<TextReply>()
        val winner = CompletableDeferred<String>()
        val pendingCleanup = mutableListOf<RecognitionGate.InputPermit>()
        val coordinator = CandidateCoordinator(
            cfg(true), OnDeviceRaceArbiter(cloudWaitMs = 2_000, sink = DecisionSink {}),
            LocalChainRunner { awaitCancellation() },
            CloudRunner { cloudStarted.complete(Unit); cloudReply.await() },
            resultListener = ResultListener { id, _ -> winner.complete(id) },
            recognitionGate = gate, onRecognitionStopped = { pendingCleanup.add(it) },
        )
        val captures = mutableListOf<CaptureEvent>()
        val events = object : EngineEvents {
            override fun onCapture(event: CaptureEvent) { captures += event }
            override fun onWake(event: WakeEvent) = Unit
            override fun onRecognized(event: AsrEvent) = Unit
            override fun onReplyCaption(turnId: String, text: String) = Unit
            override fun onAsrTurnEstablished(turnId: String, source: RecognitionSource) = Unit
            override fun setCloudPending(turnId: String, pending: Boolean) = Unit
            override fun onTurnResult(turnId: String, winner: EngineResult) = Unit
            override fun onTurnUnrecognized(turnId: String) = false
            override fun onTextFailure(turnId: String) = false
            override fun onRealtimeSpeechStarted() = Unit
            override fun onRealtimeReply(generation: Long, responseId: String, reply: StreamingAudioReply) = Unit
        }
        val seals = mutableMapOf<String, () -> Boolean>()
        val stoppedStreams = mutableListOf<String>()
        val streaming = object : StreamingCloudRunner {
            override fun beginStreamingTurn(utteranceId: String, doa: Int) = Unit
            override fun appendStreamingAudio(pcm: ByteArray) = Unit
            override fun finishStreamingTurn(utteranceId: String, submitted: () -> Boolean) { seals[utteranceId] = submitted }
            override fun cancelStreamingTurn(utteranceId: String) { stoppedStreams += utteranceId }
        }
        val input = RecognitionInput(coordinator, gate, streaming, null, this, { events },
            onStarted = {}, onVad = {}, onAudio = { _, _, _, _ -> }, onRejected = {}, onFailure = { _, e -> throw e })
        try {
            assertEquals(EngineCommandResult.Accepted, coordinator.startRecognition(1))
            assertEquals(EngineCommandResult.AlreadyInState, coordinator.startRecognition(1))
            input.onListeningStart()
            val finalizedId = input.currentUtteranceId
            input.onVadStart()
            input.finishStreamingCloudAudio()
            input.onCloudSegment(segment)
            input.onTurnSegment(segment)
            withTimeout(2_000) { cloudStarted.await() }

            input.onListeningStart()
            val revokedId = input.currentUtteranceId
            input.onVadStart()
            input.finishStreamingCloudAudio()
            assertEquals(EngineCommandResult.Accepted, coordinator.stopRecognition(0))
            assertEquals(EngineCommandResult.Accepted, coordinator.startRecognition(1))
            assertTrue(seals.getValue(finalizedId)())
            assertFalse(seals.getValue(revokedId)())
            assertFalse(coordinator.appendCloudSegment(revokedId, segment))
            assertFalse(coordinator.submitTurn(revokedId, segment))
            input.onTurnSegment(segment)
            input.onListeningStart()
            val reopenedId = input.currentUtteranceId
            input.closeStoppedInputs(pendingCleanup.single())
            assertTrue(coordinator.isCapturing(reopenedId))
            assertEquals(listOf(revokedId), stoppedStreams)

            assertEquals(EngineCommandResult.Accepted, coordinator.restartRecognitionForWake(1))
            input.closeStoppedInputs(pendingCleanup.last())
            assertFalse(coordinator.isCapturing(reopenedId))
            input.onTurnSegment(segment)
            input.onListeningStart()
            val latestId = input.currentUtteranceId
            input.onTurnSegment(segment)
            assertEquals(listOf(finalizedId, latestId), captures.filterIsInstance<CaptureEvent.Finalized>().map { it.capture.recordId })
            cloudReply.complete(TextReply("first"))
            assertEquals(finalizedId, withTimeout(2_000) { winner.await() })
        } finally {
            input.close()
            coordinator.close()
        }
    }

    @Test fun `accepted native ownership has a fixed active bound and closes every outstanding ticket`() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val legacyOverflow = CompletableDeferred<Unit>()
        val c = CandidateCoordinator(cfg(false),OnDeviceRaceArbiter(cloudWaitMs = 1,sink = DecisionSink {}),
            LocalChainRunner { if (it[0] == 99.toByte()) legacyOverflow.complete(Unit) else release.await();intent() },CloudRunner { TextReply("unused") })
        try {
            repeat(64) { id -> c.beginCapture("id-$id") { true };assertTrue(c.submitTurn("id-$id",segment)) }
            val oldest = requireNotNull(c.localAdmission("id-0"))
            c.beginCapture("overflow") { true };assertTrue(c.submitTurn("overflow",byteArrayOf(99,0)));assertNull(c.localAdmission("overflow"))
            kotlinx.coroutines.withTimeout(1000) { legacyOverflow.await() }
            repeat(64) { assertTrue(requireNotNull(c.localAdmission("id-$it")).ownerLive()) }
            c.close();assertFalse(oldest.ownerLive())
            repeat(64) { assertNull(c.localAdmission("id-$it")) }
        } finally { release.complete(Unit);c.close() }
    }
    @Test fun `local fact pressure preserves one legitimate cloud request without replacing older native owners`() = runBlocking {
        val release = CompletableDeferred<Unit>();val cloudCalled = CompletableDeferred<Unit>();val rejectedNative = CompletableDeferred<Unit>()
        val accepted = AtomicInteger();val cloudCalls = AtomicInteger();val pressure = mutableListOf<String>()
        lateinit var c: CandidateCoordinator
        c = CandidateCoordinator(cfg(true),OnDeviceRaceArbiter(cloudWaitMs = 1,sink = DecisionSink {}),
            object : LocalChainRunner {
                override suspend fun run(segment: ByteArray) = error("original identity required")
                override suspend fun run(segment: ByteArray,utteranceId: String): com.autovoice.voicecore.NluResult {
                    if (utteranceId == "overflow") {
                        assertNull(c.localAdmission(utteranceId));rejectedNative.complete(Unit)
                    } else release.await()
                    return com.autovoice.voicecore.NluResult(intent())
                }
            },CloudRunner { assertTrue(it.contentEquals(segment));cloudCalls.incrementAndGet();cloudCalled.complete(Unit);TextReply("ok") },
            onLocalAdmissionPressure = pressure::add)
        try {
            repeat(64) { id -> c.beginCapture("id-$id") { true };assertTrue(c.submitTurn("id-$id",segment)) }
            c.beginCapture("overflow") { true };assertTrue(c.appendCloudSegment("overflow",segment))
            assertTrue(c.submitTurn("overflow",segment) { accepted.incrementAndGet() })
            kotlinx.coroutines.withTimeout(1000) { cloudCalled.await();rejectedNative.await() }
            assertEquals(1,accepted.get());assertEquals(1,cloudCalls.get());assertEquals(listOf("overflow"),pressure)
            assertNull(c.localAdmission("overflow"))
            repeat(64) { assertTrue(requireNotNull(c.localAdmission("id-$it")).valid(System.nanoTime()/1_000_000)) }
        } finally { c.close();release.complete(Unit) }
    }
    @Test fun `actual accepted original request owns fixed bounded lifetime and finalization independent of next input`() = runBlocking {
        var now = 100L
        val permit = AtomicBoolean(true)
        val release = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val c = CandidateCoordinator(cfg(false),OnDeviceRaceArbiter(cloudWaitMs = 1,sink = DecisionSink {}),
            LocalChainRunner { entered.complete(Unit);release.await();intent() },CloudRunner { TextReply("unused") },
            localInferenceBudgetMs = 60_000,localClockMs = { now })
        try {
            assertNull(c.localAdmission("missing"))
            c.beginCapture("old") { permit.get() }
            assertFalse(c.submitTurn("wrong",segment));assertNull(c.localAdmission("wrong"))
            assertTrue(c.submitTurn("old",segment) {
                val unfinished = requireNotNull(c.localAdmission("old"))
                assertFalse(unfinished.finalized());permit.set(false);assertFalse(unfinished.valid(now))
            })
            entered.await()
            val facts = requireNotNull(c.localAdmission("old"))
            assertTrue(facts.finalized());assertTrue(facts.valid(now));assertEquals(60_100,facts.deadlineMs)
            c.beginCapture("new") { false }
            assertTrue(facts.valid(now));now = 60_100;assertFalse(facts.valid(now))
            assertFalse(c.submitTurn("new",segment));assertNull(c.localAdmission("new"))
            assertFalse(c.submitTurn("old",segment));assertNull(c.localAdmission("new"))
            c.close();assertFalse(facts.ownerLive());assertNull(c.localAdmission("old"))
        } finally { release.complete(Unit);c.close() }
    }

    @Test fun `local ownership is removed when worker finishes and accepted id cannot be replayed`() = runBlocking {
        val done = CompletableDeferred<Unit>()
        val c = CandidateCoordinator(cfg(false),OnDeviceRaceArbiter(cloudWaitMs = 1,sink = DecisionSink {}),
            LocalChainRunner { done.complete(Unit);intent() },CloudRunner { TextReply("unused") })
        try {
            c.beginCapture("one") { true };assertTrue(c.submitTurn("one",segment));done.await()
            withTimeoutOrNull(1000) { while (c.localAdmission("one") != null) delay(1) }
            assertNull(c.localAdmission("one"))
            c.beginCapture("one") { true };assertFalse(c.submitTurn("one",segment))
        } finally { c.close() }
    }
    private val segment = ByteArray(16) { it.toByte() }

    private fun cfg(cloudEnabled: Boolean = true, cloudWaitMs: Long = 100) = DemoConfig(
        mode = "full",
        vad = VadConfig(),
        ecnr = "",
        local = LocalConfig(asr = "fake", nlu = "fake"),
        cloud = CloudConfig(enabled = cloudEnabled, gatewayUrl = "ws://fake", waitMs = cloudWaitMs),
        mock = MockConfig(),
    )

    private fun intent() = Intent(
        schemaVersion = "1.0",
        domain = "climate",
        intent = "power_on",
        slots = emptyMap(),
        confidence = 1.0,
        source = "test",
    )

    private data class Harness(
        val coordinator: CandidateCoordinator,
        val results: MutableList<Pair<String, EngineResult>>,
        val decisions: MutableList<DecisionEntry>,
    ) : AutoCloseable {
        override fun close() = coordinator.close()
    }

    private fun harness(
        local: LocalChainRunner,
        cloud: CloudRunner,
        cloudEnabled: Boolean = true,
        cloudWaitMs: Long = 100,
        cloudText: CloudTextNluEngine? = null,
    ): Harness {
        val results = mutableListOf<Pair<String, EngineResult>>()
        val decisions = mutableListOf<DecisionEntry>()
        return Harness(
            CandidateCoordinator(
                cfg = cfg(cloudEnabled, cloudWaitMs),
                arbiter = OnDeviceRaceArbiter(
                    cloudWaitMs = cloudWaitMs,
                    sink = DecisionSink(decisions::add),
                ),
                local = local,
                cloud = cloud,
                resultListener = ResultListener { id, winner -> results += id to winner },
                cloudText = cloudText,
            ),
            results,
            decisions,
        )
    }

    @Test
    fun `open-window transcript rejects close-window action and leaves matching route eligible`() = runBlocking {
        val open = LocalCommandRules.strict("打开车窗")
        val close = LocalCommandRules.strict("关闭车窗")
        val conflict = CompletableDeferred<Unit>()
        val winner = CompletableDeferred<EngineResult>()
        val arbiter = OnDeviceRaceArbiter(cloudWaitMs = 10, sink = DecisionSink {}, onEvent = {
            if (it is OnDeviceArbiterEvent.Lost && it.reason == "conflicting_command") conflict.complete(Unit)
        })
        val candidates = CandidateCoordinator(
            cfg = cfg(), arbiter = arbiter,
            local = LocalChainRunner { close },
            cloud = CloudRunner {
                conflict.await()
                ActionReply(open, "好的", "打开车窗")
            },
            resultListener = ResultListener { _, result -> winner.complete(result) },
        )
        try {
            candidates.beginCapture("record", doa = 2)
            candidates.onTranscript("record", RecognitionSource.CLOUD, AsrResult("打开车窗")) {}
            assertTrue(candidates.appendCloudSegment("record", segment))
            assertTrue(candidates.submitTurn("record", segment))
            val selected = withTimeout(2_000) { winner.await() } as EngineResult.Cloud
            assertEquals(open, (selected.reply as ActionReply).intent)
        } finally {
            candidates.close()
        }
    }

    @Test
    fun `last contradictory candidate closes the turn without dispatching an action`() = runBlocking {
        val closed = CompletableDeferred<String>()
        val winner = CompletableDeferred<EngineResult>()
        val candidates = CandidateCoordinator(
            cfg = cfg(false), arbiter = OnDeviceRaceArbiter(sink = DecisionSink {}),
            local = LocalChainRunner { LocalCommandRules.strict("关闭车窗") },
            cloud = CloudRunner { error("offline") },
            resultListener = ResultListener { _, result -> winner.complete(result) },
            onTurnUnrecognized = { closed.complete(it) },
        )
        try {
            candidates.beginCapture("record")
            candidates.onTranscript("record", RecognitionSource.LOCAL, AsrResult("打开车窗")) {}
            assertTrue(candidates.submitTurn("record", segment))
            assertEquals("record", withTimeout(2_000) { closed.await() })
            assertFalse(winner.isCompleted)
            assertFalse(candidates.onTranscript("record", RecognitionSource.CLOUD, AsrResult("late")) {})
        } finally {
            candidates.close()
        }
    }

    @Test
    fun `semantic completion seals recognition for the original capture`() = runBlocking {
        val releaseLocal = CompletableDeferred<Unit>()
        val seen = mutableListOf<AsrEvent>()
        harness(
            local = LocalChainRunner {
                releaseLocal.await()
                intent()
            },
            cloud = CloudRunner { error("offline") },
            cloudEnabled = false,
        ).use { h ->
            val candidates = h.coordinator
            candidates.beginCapture("record", doa = 4)
            assertTrue(candidates.submitTurn("record", segment))
            assertTrue(candidates.onTranscript("record", RecognitionSource.LOCAL, AsrResult("open"), seen::add))
            releaseLocal.complete(Unit)
            assertTrue(h.awaitResult() is EngineResult.Local)
            assertFalse(candidates.onTranscript("record", RecognitionSource.CLOUD, AsrResult("late"), seen::add))
            assertEquals(listOf("open"), seen.map { it.text })
            assertEquals(setOf("record" to 4), seen.map { it.recordId to it.doa }.toSet())
        }
    }

    @Test
    fun `text waits for input finalization then enters cloud arbitration without audio`() = runBlocking {
        val called = AtomicInteger()
        harness(
            local = LocalChainRunner { error("text must not use local audio") },
            cloud = CloudRunner { error("text must not use cloud audio") },
            cloudText = CloudTextNluEngine { _, text ->
                called.incrementAndGet()
                TextReply("answer: $text")
            },
        ).use { h ->
            assertEquals(TextSubmission.ACCEPTED, h.coordinator.reserveText("req-1", "导航到公司"))
            assertEquals(TextSubmission.DUPLICATE_REQUEST, h.coordinator.reserveText("req-1", "导航到公司"))
            delay(30)
            assertEquals(0, called.get(), "model must not run before synthetic input finalization")
            assertTrue(h.coordinator.commitText("req-1"))
            assertFalse(h.coordinator.commitText("req-1"))
            assertFalse(h.coordinator.cancelText("req-1"))
            assertEquals("answer: 导航到公司", (h.awaitResult() as EngineResult.Cloud).reply.let { (it as TextReply).text })
            assertEquals(1, called.get())
            assertEquals("cloud_won", h.decisions.single().reason)
        }
    }

    @Test
    fun `text admission is bounded and requires a configured cloud route`() {
        val held = CloudTextNluEngine { _, _ -> awaitCancellation() }
        harness(LocalChainRunner { intent() }, CloudRunner { TextReply("unused") }, cloudText = held).use { h ->
            assertEquals(TextSubmission.ACCEPTED, h.coordinator.reserveText("one", "a"))
            assertEquals(TextSubmission.ACCEPTED, h.coordinator.reserveText("two", "b"))
            assertEquals(TextSubmission.BUSY, h.coordinator.reserveText("three", "c"))
        }
        harness(LocalChainRunner { intent() }, CloudRunner { TextReply("unused") }).use { h ->
            assertEquals(TextSubmission.NO_ROUTE, h.coordinator.reserveText("one", "a"))
        }
    }

    @Test
    fun `rejected text releases its slot immediately and keeps the request ID reserved for deduplication`() {
        val calls = AtomicInteger()
        harness(LocalChainRunner { intent() }, CloudRunner { TextReply("unused") },
            cloudText = CloudTextNluEngine { _, _ -> calls.incrementAndGet(); TextReply("answered") }).use { h ->
            val c = h.coordinator
            assertEquals(TextSubmission.ACCEPTED, c.reserveText("held", "a"))
            assertEquals(TextSubmission.ACCEPTED, c.reserveText("rejected", "b"))
            assertTrue(c.cancelText("rejected"))
            assertFalse(c.cancelText("rejected"))
            assertFalse(c.commitText("rejected"))
            assertEquals(TextSubmission.DUPLICATE_REQUEST, c.reserveText("rejected", "b"))
            assertEquals(TextSubmission.ACCEPTED, c.reserveText("replacement", "c"))
            assertEquals(TextSubmission.BUSY, c.reserveText("overflow", "d"))
            assertEquals(0, calls.get())
        }
    }

    @Test
    fun `close before commit retires all text reservations without invoking cloud`() {
        val calls = AtomicInteger()
        val h = harness(LocalChainRunner { intent() }, CloudRunner { TextReply("unused") },
            cloudText = CloudTextNluEngine { _, _ -> calls.incrementAndGet(); TextReply("answered") })
        val c = h.coordinator
        assertEquals(TextSubmission.ACCEPTED, c.reserveText("old", "a"))
        h.close()
        assertFalse(c.commitText("old"))
        assertFalse(c.cancelText("old"))
        assertEquals(TextSubmission.NO_ROUTE, c.reserveText("new", "b"))
        assertEquals(0, calls.get())
    }

    @Test
    fun `cancel cannot steal a request while commit publishes input acceptance`() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        val result = CompletableDeferred<EngineResult>()
        val c = CandidateCoordinator(cfg(), OnDeviceRaceArbiter(sink = DecisionSink {}),
            LocalChainRunner { error("audio") }, CloudRunner { error("audio") },
            resultListener = ResultListener { _, value -> result.complete(value) },
            cloudText = CloudTextNluEngine { _, _ -> TextReply("answered") },
            onTextInputFinalized = {
                entered.countDown()
                check(resume.await(3, java.util.concurrent.TimeUnit.SECONDS))
            })
        try {
            assertEquals(TextSubmission.ACCEPTED, c.reserveText("one", "a"))
            val commit = java.util.concurrent.CompletableFuture.supplyAsync { c.commitText("one") }
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(c.cancelText("one"))
            resume.countDown()
            assertTrue(commit.get(2, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(withTimeout(2_000) { result.await() } is EngineResult.Cloud)
        } finally {
            resume.countDown()
            c.close()
        }
    }
    @Test
    fun `throwing input acceptance frees capacity and discards captions before arbitration`() {
        val calls = AtomicInteger()
        val captions = mutableListOf<String>()
        val c = CandidateCoordinator(
            cfg(), OnDeviceRaceArbiter(sink = DecisionSink {}),
            LocalChainRunner { error("audio") }, CloudRunner { error("audio") },
            cloudText = CloudTextNluEngine { _, _ ->
                calls.incrementAndGet()
                TextReply("answered")
            },
            onTextInputFinalized = { error("acceptance failed") },
            onReplyCaption = { _, text -> captions.add(text) },
        )
        try {
            assertEquals(TextSubmission.ACCEPTED, c.reserveText("held", "a"))
            assertEquals(TextSubmission.ACCEPTED, c.reserveText("failed", "b"))
            org.junit.jupiter.api.assertThrows<IllegalStateException> { c.commitText("failed") }
            c.captions.accept("failed", "late", true)
            c.releaseReplyText("failed")
            assertTrue(captions.isEmpty())
            assertFalse(c.cancelText("failed"))
            assertEquals(TextSubmission.DUPLICATE_REQUEST, c.reserveText("failed", "retry"))
            assertEquals(TextSubmission.ACCEPTED, c.reserveText("replacement", "c"))
            assertEquals(0, calls.get())
        } finally {
            c.close()
        }
    }
    private suspend fun Harness.awaitResult(timeoutMs: Long = 1_000): EngineResult? {
        withTimeoutOrNull(timeoutMs) {
            while (results.isEmpty()) delay(5)
        }
        return results.firstOrNull()?.second
    }

    @Test
    fun `fast cloud candidate wins without producing dialogue state`() = runBlocking {
        harness(
            local = LocalChainRunner { delay(200); intent() },
            cloud = CloudRunner { delay(10); TextReply("cloud") },
        ).use { h ->
            h.coordinator.beginCapture("turn-1")
            assertTrue(h.coordinator.appendCloudSegment("turn-1", segment))
            assertTrue(h.coordinator.submitTurn("turn-1", segment))

            assertTrue(h.awaitResult() is EngineResult.Cloud)
            assertFalse(h.coordinator.isCapturing("turn-1"))
            assertEquals("cloud_won", h.decisions.single().reason)
        }
    }

    @Test
    fun `ordinary local waits for cloud window then wins`() = runBlocking {
        harness(
            local = LocalChainRunner { intent() },
            cloud = CloudRunner { delay(500); TextReply("late") },
            cloudWaitMs = 30,
        ).use { h ->
            h.coordinator.beginCapture("turn-1")
            h.coordinator.appendCloudSegment("turn-1", segment)
            h.coordinator.submitTurn("turn-1", segment)

            assertTrue(h.awaitResult() is EngineResult.Local)
            assertEquals("cloud_timeout_use_local", h.decisions.single().reason)
        }
    }

    @Test
    fun `winner does not cancel losing candidate`() = runBlocking {
        val cloudStarted = CompletableDeferred<Unit>()
        val cloudCancelled = AtomicBoolean(false)
        harness(
            local = LocalChainRunner { intent() },
            cloud = CloudRunner {
                cloudStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cloudCancelled.set(true)
                }
            },
            cloudWaitMs = 20,
        ).use { h ->
            h.coordinator.beginCapture("turn-1")
            h.coordinator.appendCloudSegment("turn-1", segment)
            h.coordinator.submitTurn("turn-1", segment)
            cloudStarted.await()

            assertTrue(h.awaitResult() is EngineResult.Local)
            assertFalse(cloudCancelled.get())
        }
    }

    @Test
    fun `late old winner is delivered while newer capture remains owned`() = runBlocking {
        val oldCloud = CompletableDeferred<TextReply>()
        harness(
            local = LocalChainRunner { awaitCancellation() },
            cloud = CloudRunner { oldCloud.await() },
            cloudWaitMs = 2_000,
        ).use { h ->
            h.coordinator.beginCapture("old")
            h.coordinator.appendCloudSegment("old", segment)
            h.coordinator.submitTurn("old", segment)
            h.coordinator.beginCapture("new")
            oldCloud.complete(TextReply("late"))

            assertTrue(h.awaitResult() is EngineResult.Cloud)
            assertTrue(h.coordinator.isCapturing("new"))
            assertEquals("old", h.results.single().first)
        }
    }

    @Test
    fun `cloud unavailable and missing cloud audio use distinct local reasons`() = runBlocking {
        harness(
            local = LocalChainRunner { intent() },
            cloud = CloudRunner { error("cloud must not run") },
        ).use { h ->
            h.coordinator.onCloudUnavailable()
            h.coordinator.beginCapture("offline")
            assertFalse(h.coordinator.appendCloudSegment("offline", segment))
            h.coordinator.submitTurn("offline", segment)
            assertTrue(h.awaitResult() is EngineResult.Local)
            assertEquals("cloud_unreachable", h.decisions.single().reason)
        }

        harness(
            local = LocalChainRunner { intent() },
            cloud = CloudRunner { error("cloud must not run") },
        ).use { h ->
            h.coordinator.beginCapture("no-vad")
            h.coordinator.submitTurn("no-vad", segment)
            assertTrue(h.awaitResult() is EngineResult.Local)
            assertEquals("no_cloud_segment", h.decisions.single().reason)
        }
    }

    @Test
    fun `unknown local candidate wins when cloud route is absent`() = runBlocking {
        harness(
            local = LocalChainRunner { Intent.unknown("test") },
            cloud = CloudRunner { error("cloud must not run") },
        ).use { h ->
            h.coordinator.beginCapture("turn-1")
            h.coordinator.submitTurn("turn-1", segment)
            val result = h.awaitResult() as EngineResult.Local
            assertTrue(result.nlu.intent.isUnknown())
            assertEquals("no_cloud_segment", h.decisions.single().reason)
        }
    }

    @Test
    fun `capture identity rejects stale segments submissions and cancellation`() {
        harness(LocalChainRunner { intent() }, CloudRunner { TextReply("cloud") }).use { h ->
            h.coordinator.beginCapture("current")
            assertFalse(h.coordinator.appendCloudSegment("stale", segment))
            assertFalse(h.coordinator.submitTurn("stale", segment))
            assertFalse(h.coordinator.cancelCapture("stale"))
            assertTrue(h.coordinator.cancelCapture("current"))
            assertFalse(h.coordinator.isCapturing("current"))
        }
    }

    @Test
    fun `cloud segments concatenate into one provider call`() = runBlocking {
        val calls = AtomicInteger()
        val audio = AtomicReference<ByteArray>()
        harness(
            local = LocalChainRunner { delay(300); intent() },
            cloud = CloudRunner {
                calls.incrementAndGet()
                audio.set(it)
                TextReply("cloud")
            },
        ).use { h ->
            h.coordinator.beginCapture("turn-1")
            h.coordinator.appendCloudSegment("turn-1", segment)
            h.coordinator.appendCloudSegment("turn-1", segment)
            h.coordinator.submitTurn("turn-1", segment)

            assertTrue(h.awaitResult() is EngineResult.Cloud)
            assertEquals(1, calls.get())
            assertEquals(segment.toList() + segment.toList(), audio.get().toList())
        }
    }

    @Test
    fun `transport failure opens local gate and request failure does not latch route`() = runBlocking {
        val calls = AtomicInteger()
        harness(
            local = LocalChainRunner { intent() },
            cloud = CloudRunner {
                when (calls.incrementAndGet()) {
                    1 -> throw CloudUnavailableException("down")
                    2 -> throw CloudRequestFailedException("busy")
                    else -> TextReply("recovered")
                }
            },
        ).use { h ->
            h.coordinator.beginCapture("one")
            h.coordinator.appendCloudSegment("one", segment)
            h.coordinator.submitTurn("one", segment)
            assertTrue(h.awaitResult() is EngineResult.Local)
            assertEquals("cloud_unreachable", h.decisions.last().reason)

            h.results.clear()
            h.decisions.clear()
            h.coordinator.onCloudAvailable()
            h.coordinator.beginCapture("two")
            h.coordinator.appendCloudSegment("two", segment)
            h.coordinator.submitTurn("two", segment)
            assertTrue(h.awaitResult() is EngineResult.Local)
            assertEquals("cloud_request_failed", h.decisions.last().reason)

            h.results.clear()
            h.decisions.clear()
            h.coordinator.beginCapture("three")
            h.coordinator.appendCloudSegment("three", segment)
            h.coordinator.submitTurn("three", segment)
            assertTrue(h.awaitResult() is EngineResult.Cloud)
            assertEquals(3, calls.get())
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun submissionDeadlineCoversQueueRunnerAndAudioAcceptance() = runTest {
        for (ms in listOf(59_999L, 60_000L, 60_001L)) {
            var now = 0L
            var starts = 0
            var failures = 0
            var localStarts = 0
            val c = CandidateCoordinator(cfg(), OnDeviceRaceArbiter(sink = DecisionSink {}),
                LocalChainRunner { localStarts++; intent() },
                CloudRunner { starts++; TextReply("voice") },
                cloudText = CloudTextNluEngine { _, _ ->
                    assertEquals(now, currentCoroutineContext()[TurnWaitOwner]!!.clockNanos())
                    starts++
                    awaitCancellation()
                },
                onTextFailure = { _, error -> assertTrue(error is CloudRequestFailedException); failures++ },
                turnClockNanos = { now }, candidateDispatcher = StandardTestDispatcher(testScheduler))
            try {
                assertEquals(TextSubmission.ACCEPTED, c.reserveText("held", "held"))
                assertEquals(TextSubmission.ACCEPTED, c.reserveText("text", "test"))
                c.confirmTurn("text")
                assertTrue(c.commitText("text"))
                assertEquals(TextSubmission.BUSY, c.reserveText("third", "test"))
                now = ms * 1_000_000
                runCurrent()
                assertEquals(if (ms < 60_000) 1 else 0, starts)
                now = 60_000_000_000
                advanceTimeBy(60_001)
                runCurrent()
                assertEquals(1, failures)
                assertEquals(TextSubmission.ACCEPTED, c.reserveText("third", "test"))
                c.beginCapture("voice")
                c.confirmTurn("voice")
                assertTrue(c.appendCloudSegment("voice", segment))
                assertTrue(c.submitTurn("voice", segment) { now += ms * 1_000_000 })
                runCurrent()
                assertEquals(if (ms < 60_000) 2 else 0, starts)
                assertEquals(1, localStarts)
            } finally {
                c.close()
            }
        }
    }
}
