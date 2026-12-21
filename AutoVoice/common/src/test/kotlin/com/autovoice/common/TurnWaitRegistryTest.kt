package com.autovoice.common

import com.autovoice.common.api.TurnWaitOwner
import com.autovoice.common.api.TurnRetired
import com.autovoice.gatewayclient.*
import com.autovoice.voicecore.StreamingAudioReply
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TurnWaitRegistryTest {
    @Test fun segmentOnlyProgressReachesTextWithoutSettlingOrRenewingIt() = runTest {
        var now = 0L
        with(Fixture(this, offer = false, clock = { now })) {
            val events = mutableListOf<String>()
            val speechEvents = GatewaySpeechCommunication(bridge, { _, _ -> error("unused") }, { _, _ -> error("unused") })
            speechEvents.subscribeNlu(object : com.autovoice.common.api.SpeechNluListener {
                override fun onDecision(entry: com.autovoice.voicecore.DecisionEntry) = Unit
                override fun onPending(turnId: String) { events += "pending:$turnId" }
                override fun onReplyText(text: String, isFinal: Boolean, turnId: String) { events += "$text:$turnId" }
            })
            speechEvents.subscribeAsr(object : com.autovoice.common.api.SpeechAsrListener {
                override fun onTurnEstablished(turnId: String) { events += "start:$turnId" }
                override fun onTranscript(text: String, isFinal: Boolean, turnId: String) { events += "asr:$turnId" }
            })
            client.connect()
            val wait = bridge.waits.open("s", "u", "r")
            val epoch = bridge.bind(wait)
            val body = JsonParser.parseString("""{"segmentId":"s"}""").asJsonObject
            assertNull(bridge.waits.progressTurn(body, epoch - 1, asr = false))
            assertNull(bridge.waits.progressTurn(JsonParser.parseString("{}").asJsonObject, epoch, asr = false))
            fun emit(type: String, segment: String = "s", extra: String = "") =
                wire.receive("""{"type":"$type","payload":{"segmentId":"$segment","text":"part"$extra}}""")
            now = 59_999_000_000
            emit("pending")
            emit("reply_partial")
            emit("pending", extra = ""","requestId":"r","utteranceId":"u"""")
            emit("pending", "other")
            emit("asr_partial")
            emit("asr_turn_started")
            for (key in listOf("requestId", "utteranceId", "inReplyToEventId")) {
                emit("pending", extra = ""","$key":"wrong"""")
                emit("reply_partial", extra = ""","$key":null""")
            }
            emit("asr_partial", extra = ""","requestId":"r"""")
            emit("asr_turn_started", extra = ""","requestId":"r"""")
            wire.start("s")
            wire.reply("s")
            runCurrent()
            assertFalse(wait.deferred.isCompleted)
            assertEquals(listOf("pending:u", "part:u", "pending:u"), events)
            val voice = bridge.newReplySlot("v", "voice")
            emit("asr_turn_started", "v")
            emit("asr_partial", "v")
            emit("pending", "v")
            now = 60_000_000_000
            emit("pending")
            runCurrent()
            assertEquals(listOf("start:voice", "asr:voice", "pending:voice"), events.drop(3))
            assertTrue(wait.deferred.isCancelled)
            voice.cancel()
        }
    }

    @Test fun hardDeadlineIncludesOpeningAndFinishedCapture() = runTest {
        val client = GatewayClient("ws://test", GatewaySocketTransport { _, _ -> error("unexpected open") })
        val bridge = GatewayBridge(client, backgroundScope, waitClockNanos = { currentTime * 1_000_000 })
        val sender = GatewayProtocolSender(client)
        val text = GatewayBusinessTextChannel(client, bridge, sender, { awaitCancellation() }, { "s" }, {})
        val voice = GatewayBusinessSpeechChannel(client, bridge, sender, backgroundScope,
            { awaitCancellation() }, { "s" }, { null }, { _, _ -> }, {})
        val a = async { runCatching { text.run("a", "test") } }
        val b = async { runCatching { voice.run(ByteArray(32_000), "b") } }
        voice.beginStreamingTurn("c")
        voice.finishStreamingTurn("c") { true }
        val c = async { runCatching { voice.run(byteArrayOf(), "c") } }
        advanceTimeBy(59_999)
        val waits = listOf(a, b, c)
        assertTrue(waits.none { it.isCompleted })
        advanceTimeBy(1)
        runCurrent()
        assertTrue(waits.all { it.isCompleted })
        assertTrue(waits.all { it.await().isFailure })
        advanceTimeBy(1)
        assertFalse(voice.isInputFinalized("c"))
    }

    private class Wire(val listener: GatewaySocketListener) : GatewaySocket {
        val sent = mutableListOf<String>()
        var reject = false
        fun receive(frame: String) = listener.onText(this, frame)
        override fun send(text: String): Boolean {
            sent += text
            if (sent.size == 1) receive("""{"type":"ready","payload":{"sessionId":"s","capabilities":["turn_terminal_v1","navigation_proposal_v1","text_recognition_v1"]}}""")
            return !reject
        }
        val pcm = mutableListOf<Int>()
        var onChunk: () -> Unit = {}
        override fun send(bytes: ByteArray): Boolean {
            onChunk()
            pcm.add(bytes.first().toInt())
            return !reject
        }
        override fun close(code: Int, reason: String) = true
        override fun cancel() {}
        fun start(s: String) = receive("""{"type":"audio_reply_start","payload":{"segmentId":"$s","mime":"audio/pcm","sampleRate":16000,"channels":1,"encoding":"pcm"}}""")
        fun terminal(s: String, u: String, extra: String = "") =
            receive("""{"type":"turn_terminal","payload":{"segmentId":"$s","utteranceId":"$u","reason":"SUPERSEDED"$extra}}""")
        fun reply(s: String) = receive("""{"type":"reply","payload":{"kind":"text","text":"ok","segmentId":"$s"}}""")
        fun lastSegment() = JsonParser.parseString(sent.last()).asJsonObject["payload"].asJsonObject.id("segmentId")!!
    }

    private inner class Fixture(test: TestScope, offer: Boolean = true, navigation: Boolean = false,
                                clock: () -> Long = { test.currentTime * 1_000_000 }) {
        private val scope = test.backgroundScope
        lateinit var wire: Wire
        val client = GatewayClient("ws://test", GatewaySocketTransport { _, listener ->
            Wire(listener).also { wire = it }
        }, turnTerminal = offer, navigationProposals = navigation)
        val bridge = GatewayBridge(client, scope, waitClockNanos = clock)
        val sender = GatewayProtocolSender(client)
        val text = GatewayBusinessTextChannel(client, bridge, sender, { client.connect() }, { "s" }, {})
        val speech = GatewayBusinessSpeechChannel(client, bridge, sender, scope, { client.connect() },
            { "s" }, { null }, { _, _ -> }, {})
    }

    @Test fun overflowBeforeStartLeavesTheConnectionUntouched() = runTest {
        with(Fixture(this)) {
            client.connect()
            speech.beginStreamingTurn("u")
            repeat(140) { speech.appendStreamingAudio(byteArrayOf(9)) }
            runCurrent()
            assertEquals(1, wire.sent.size) // hello only
            assertTrue(wire.pcm.isEmpty())
            assertEquals(0 to 0, bridge.waits.snapshot())
        }
    }

    @Test fun overflowCancelsOnlyTheStartedSegmentOnce() = runTest {
        with(Fixture(this)) {
            speech.beginStreamingTurn("u")
            speech.appendStreamingAudio(byteArrayOf(1))
            runCurrent()
            val segment = wire.lastSegment()
            // The test dispatcher holds the sender until the queue has overflowed.
            repeat(140) { speech.appendStreamingAudio(byteArrayOf(9)) }
            runCurrent()
            assertTrue(runCatching { speech.run(byteArrayOf(), "u") }.exceptionOrNull()
                ?.message?.contains("overflow") == true)
            speech.cancelStreamingTurn("u")
            assertEquals(listOf(1), wire.pcm)
            assertEquals(1, wire.sent.count { "audio_start" in it })
            assertEquals(0, wire.sent.count { "audio_end" in it })
            assertEquals(1, wire.sent.count { "cancel_turn" in it })
            assertEquals(segment, wire.lastSegment())
            assertEquals(0, speech.uploadCount)
            assertEquals(0 to 0, bridge.waits.snapshot())
        }
    }

    @Test fun failedChunkCleansUpUnlessTheOriginalSocketIsGone() = runTest {
        for (replace in listOf(false, true)) with(Fixture(this)) {
            speech.beginStreamingTurn("u")
            runCurrent()
            val old = wire
            val segment = old.lastSegment()
            old.onChunk = {
                if (replace) {
                    client.disconnect()
                    runBlocking { client.connect() }
                }
                error("chunk failed")
            }
            speech.appendStreamingAudio(byteArrayOf(1))
            runCurrent()
            assertEquals(if (replace) 0 else 1, old.sent.count { "cancel_turn" in it })
            if (replace) {
                assertNotSame(old, wire)
                assertFalse(wire.sent.any { "cancel_turn" in it })
            } else assertEquals(segment, old.lastSegment())
            assertEquals(0 to 0, bridge.waits.snapshot())
        }
    }

    @Test fun cancellingWorkerWhileWaitingForPcmReleasesCapture() = runTest {
        with(Fixture(this)) {
            val job = SupervisorJob()
            val upload = GatewayBusinessSpeechChannel(client, bridge, sender, CoroutineScope(coroutineContext + job),
                { client.connect() }, { "s" }, { null }, { _, _ -> }, {})
            upload.beginStreamingTurn("u")
            runCurrent()
            val segment = wire.lastSegment()
            job.cancelAndJoin()
            assertEquals(1, wire.sent.count { "cancel_turn" in it })
            assertEquals(segment, wire.lastSegment())
            assertEquals(0 to 0, bridge.waits.snapshot())
        }
    }

    @Test fun openCaptureOnlyEchoesLocalCancellation() = runTest {
        for (local in listOf(true, false)) with(Fixture(this)) {
            speech.beginStreamingTurn("u")
            runCurrent()
            val segment = wire.lastSegment()
            if (local) speech.cancelStreamingTurn("u") else wire.terminal(segment, "u")
            runCurrent()
            speech.cancelStreamingTurn("u")
            assertEquals(if (local) 1 else 0, wire.sent.count { "cancel_turn" in it })
            assertEquals(0 to 0, bridge.waits.snapshot())
        }
    }

    @Test fun batchChunkFailureAlsoReleasesStartedCapture() = runTest {
        with(Fixture(this)) {
            client.connect()
            wire.onChunk = { error("broken chunk") }
            assertTrue(runCatching { speech.run(byteArrayOf(1), "u") }.isFailure)
            assertEquals(1, wire.sent.count { "cancel_turn" in it })
            assertFalse(wire.sent.any { "audio_end" in it })
            assertEquals(0 to 0, bridge.waits.snapshot())
        }
    }

    @Test fun textNeedsThreeIdsAndOnlyExplicitCancellationSendsCancel() = runTest {
        with(Fixture(this)) {
            val a = async { runCatching { text.run("r", "test", utteranceId = "u") } }
            runCurrent()
            assertTrue(wire.sent.first().contains("turn_terminal_v1"))
            val s = wire.lastSegment()
            wire.terminal(s, "u")
            wire.terminal(s, "u", ""","requestId":"wrong"""")
            wire.terminal(s, "wrong", ""","requestId":"r"""")
            wire.receive("""{"type":"error","payload":{"segmentId":"$s","requestId":"wrong","code":"BUSY"}}""")
            runCurrent()
            assertFalse(a.isCompleted)
            wire.terminal(s, "u", ""","requestId":"r"""")
            wire.reply(s)
            runCurrent()
            assertTrue(a.await().exceptionOrNull() is TurnRetired)
            assertEquals(0 to 0, bridge.waits.snapshot())
            assertNull(bridge.segmentForTurn("u"))
            val b = async { text.run("b", "test") }
            runCurrent()
            b.cancelAndJoin()
            assertEquals(1, wire.sent.count { "cancel_turn" in it })
            wire.reject = true
            assertTrue(runCatching { text.run("c", "test") }.isFailure)
            assertEquals(0 to 0, bridge.waits.snapshot())
        }
    }

    @Test fun oldPeerPendingCannotRenewAndLongValidRequestSurvives() = runTest {
        with(Fixture(this, offer = false)) {
            val a = async { runCatching { text.run("a", "test") } }
            runCurrent()
            assertFalse(wire.sent.first().contains("turn_terminal_v1"))
            val s = wire.lastSegment()
            wire.terminal(s, "a", ""","requestId":"a"""")
            val b = async { text.run("b", "test") }
            advanceTimeBy(20_001)
            wire.receive("""{"type":"reply","payload":{"kind":"text","text":"ok","segmentId":"${wire.lastSegment()}","requestId":"b"}}""")
            runCurrent()
            assertTrue(b.isCompleted)
            repeat(2) {
                wire.receive("""{"type":"pending","payload":{"segmentId":"$s","requestId":"a"}}""")
                advanceTimeBy(19_999)
            }
            assertFalse(a.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(a.isCompleted && a.await().isFailure)
            assertEquals(0 to 0, bridge.waits.snapshot())
            assertFalse(wire.sent.any { "cancel_turn" in it })
        }
    }

    @Test fun streamHandoffIndependentTailIdleTtsAndChat() = runTest {
        with(Fixture(this)) {
            client.connect()
            val tts = bridge.newTtsSlot("tts-1")
            runCurrent()
            val a = bridge.newReplySlot("a", "A")
            val b = bridge.newReplySlot("b", "B")
            wire.start("a")
            wire.start("b")
            runCurrent()
            val first = a.await() as StreamingAudioReply
            val second = b.await() as StreamingAudioReply
            assertEquals(0 to 2, bridge.waits.snapshot())
            bridge.beginChat("chat")
            bridge.finishChat()
            wire.terminal("a", "A")
            wire.receive(javaClass.getResource("/gateway-tts-response.json")!!.readText())
            runCurrent()
            assertTrue(tts.isCompleted && !tts.isCancelled)
            assertTrue(first.completion.isCancelled)
            advanceTimeBy(19_999)
            wire.listener.onBinary(wire, byteArrayOf(1, 2))
            runCurrent()
            assertArrayEquals(byteArrayOf(1, 2), second.chunks.receive())
            advanceTimeBy(19_999)
            assertFalse(second.completion.isCompleted)
            wire.receive("""{"type":"audio_reply_end","payload":{"segmentId":"b","asrText":"ok"}}""")
            runCurrent()
            assertEquals("ok", second.completion.await().asrText)
            val c = bridge.newReplySlot("c", "C")
            wire.start("c")
            runCurrent()
            val third = c.await() as StreamingAudioReply
            advanceTimeBy(19_999)
            assertFalse(third.completion.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(third.completion.isCancelled)
            assertEquals(0 to 0, bridge.waits.snapshot())
        }
    }

    @Test fun legacyTwoIdReplyCanDecodeEchoWithoutWeakeningTerminal() = runTest {
        with(Fixture(this)) {
            client.connect()
            val wait = bridge.newReplySlot("same", "same")
            wire.terminal("same", "same", ""","requestId":"same"""")
            wire.receive("""{"type":"reply","payload":{"segmentId":"same","requestId":"wrong","kind":"text","text":"bad"}}""")
            runCurrent()
            assertFalse(wait.isCompleted)
            wire.receive("""{"type":"reply","payload":{"segmentId":"same","requestId":"same","kind":"text","text":"ok"}}""")
            runCurrent()
            assertTrue(wait.isCompleted && !wait.isCancelled)
        }
    }

    @Test fun heldNavigationTailAndEpochReuse() = runTest {
        with(Fixture(this, navigation = true)) {
            client.connect()
            runCurrent()
            val a = bridge.newReplySlot("seg-1", "t1")
            wire.start("seg-1")
            runCurrent()
            assertFalse(a.isCompleted)
            wire.receive(javaClass.getResource("/gateway-navigation-proposal-stream.json")!!.readText())
            runCurrent()
            assertTrue(a.await() is com.autovoice.voicecore.ProposalReply)
            val old = bridge.newReplySlot("same", "u")
            val oldWire = wire
            client.disconnect()
            assertTrue(old.isCancelled)
            client.connect()
            val next = bridge.newReplySlot("same", "u")
            oldWire.terminal("same", "u")
            runCurrent()
            assertFalse(next.isCompleted)
            wire.reply("same")
            runCurrent()
            assertTrue(next.isCompleted && !next.isCancelled)
        }
    }

    @Test fun retiredBeforeStreamingOwnerAttaches() = runTest {
        with(Fixture(this)) {
            for (earlyHead in listOf(false, true)) {
                val id = "old-$earlyHead"
                speech.beginStreamingTurn(id)
                speech.appendStreamingAudio(ByteArray(32_000))
                speech.finishStreamingTurn(id) { true }
                runCurrent()
                val segment = requireNotNull(bridge.segmentForTurn(id))
                if (earlyHead) {
                    wire.start(segment)
                    runCurrent()
                    assertEquals(0, speech.uploadCount)
                } else assertEquals(1, speech.uploadCount)
                val owner = TurnWaitOwner()
                owner.retire()
                val result = withContext(owner) { runCatching { speech.run(ByteArray(32_000), id) } }
                runCurrent()
                assertTrue(result.exceptionOrNull() is TurnRetired)
                assertEquals(0, speech.uploadCount)
                assertEquals(0 to 0, bridge.waits.snapshot())
            }
            assertEquals(2, wire.sent.count { "audio_start" in it })
            assertFalse(wire.sent.any { "cancel_turn" in it })
        }
    }

    @Test fun retirementBeforeDispatchAndDuringWaitDoesNotReplay() = runTest {
        with(Fixture(this)) {
            val obsolete = TurnWaitOwner().apply { retire() }
            withContext(obsolete) {
                assertTrue(runCatching { text.run("late", "test") }.exceptionOrNull() is TurnRetired)
            }
            assertNull(client.connectionEpoch)
            val expired = TurnWaitOwner(System.nanoTime() - 60_000_000_000)
            withContext(expired) {
                assertTrue(runCatching { speech.run(byteArrayOf(1), "expired") }.isFailure)
            }
            assertNull(client.connectionEpoch)
            repeat(1000) { i ->
                val ownerA = TurnWaitOwner()
                val ownerB = TurnWaitOwner()
                val a = async(ownerA) { runCatching { text.run("a$i", "test") } }
                if (i % 2 == 0) {
                    speech.beginStreamingTurn("b$i")
                    speech.appendStreamingAudio(ByteArray(32_000))
                    speech.finishStreamingTurn("b$i") { true }
                }
                val b = async(ownerB) { runCatching { speech.run(ByteArray(32_000), "b$i") } }
                runCurrent()
                assertEquals(2 to 0, bridge.waits.snapshot())
                ownerA.retire()
                ownerA.retire()
                assertEquals(1 to 0, bridge.waits.snapshot())
                ownerB.retire()
                runCurrent()
                assertTrue(a.await().exceptionOrNull() is TurnRetired)
                assertTrue(b.await().exceptionOrNull() is TurnRetired)
                assertEquals(0 to 0, bridge.waits.snapshot())
                assertFalse(speech.isInputFinalized("b$i"))
                assertEquals(0, speech.uploadCount)
            }
            assertEquals(1000, wire.sent.count { "audio_start" in it })
            assertEquals(1000, wire.sent.count { "audio_end" in it })
            assertFalse(wire.sent.any { "cancel_turn" in it })
            val next = async { text.run("next", "test") }
            runCurrent()
            wire.receive("""{"type":"reply","payload":{"kind":"text","text":"ok","segmentId":"${wire.lastSegment()}","requestId":"next"}}""")
            runCurrent()
            assertTrue(next.isCompleted && !next.isCancelled)
        }
    }

    @Test fun earlyFinishedUploadDoesNotReplayAndContentMappingSurvivesReply() = runTest {
        with(Fixture(this)) {
            speech.beginStreamingTurn("old")
            speech.appendStreamingAudio(ByteArray(32_000))
            speech.finishStreamingTurn("old") { true }
            runCurrent()
            val segment = requireNotNull(bridge.segmentForTurn("old"))
            speech.beginStreamingTurn("new")
            runCurrent()
            wire.terminal(segment, "old")
            runCurrent()
            assertEquals(1, speech.uploadCount)
            val failure = runCatching { speech.run(ByteArray(32_000), "old") }.exceptionOrNull()
            assertTrue(failure is TurnRetired)
            assertEquals(2, wire.sent.count { "audio_start" in it })
            assertFalse(wire.sent.any { "cancel_turn" in it })
            speech.finishStreamingTurn("new") { true }
            runCurrent()
            val fresh = requireNotNull(bridge.segmentForTurn("new"))
            wire.reply(fresh)
            runCurrent()
            assertEquals(0, speech.uploadCount)
            assertTrue(speech.run(byteArrayOf(), "new") is com.autovoice.voicecore.TextReply)
            wire.terminal(fresh, "new")
            runCurrent()
            assertEquals(fresh, bridge.segmentForTurn("new"))
            assertEquals(0 to 0, bridge.waits.snapshot())
        }
    }

    @Test fun everyPairOfExitsHasOneWinner() = runTest {
        val registry = Fixture(this).bridge.waits
        val exits = listOf<(TurnWaitRegistry.Wait) -> Boolean>(
            { it.succeed(com.autovoice.voicecore.TextReply("ok")) },
            { it.fail(GatewayRemoteException("BUSY", "busy")) },
            { it.fail(TurnRetired("SUPERSEDED")) },
            { it.fail(CancellationException("cancel")) },
            { it.fail(com.autovoice.voicecore.session.CloudRequestFailedException("timeout")) },
            { it.fail(GatewayException("closed")) },
        )
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            for (left in exits) for (right in exits) {
                val wait = registry.open("seg", "turn")
                assertTrue(left(wait))
                assertFalse(right(wait))
                val other = registry.open("seg", "turn")
                val barrier = java.util.concurrent.CyclicBarrier(2)
                val results = listOf(left, right).map { exit ->
                    pool.submit<Boolean> {
                        barrier.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        exit(other)
                    }
                }
                assertEquals(1, results.count { it.get(5, java.util.concurrent.TimeUnit.SECONDS) })
                assertTrue(other.deferred.isCompleted)
                assertEquals(0 to 0, registry.snapshot())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun heldStreamProgressCannotExtendOriginalBudget() = runTest {
        with(Fixture(this, navigation = true)) {
            client.connect()
            runCurrent()
            val a = bridge.newReplySlot("a", "A")
            wire.start("a")
            repeat(3) {
                advanceTimeBy(15_000)
                wire.listener.onBinary(wire, byteArrayOf(1, 2))
            }
            advanceTimeBy(14_999)
            assertFalse(a.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(a.isCancelled)
            assertEquals(0 to 0, bridge.waits.snapshot())
        }
    }

    @Test fun expiredSuccessCannotBeatPausedTimer() = runTest {
        val waits = Fixture(this).bridge.waits
        for (ms in listOf(59_999L, 60_000L, 60_001L)) {
            var now = 0L
            val wait = waits.open("s", "u", owner = TurnWaitOwner(0) { now })
            now = ms * 1_000_000
            assertEquals(ms < 60_000, wait.succeed(com.autovoice.voicecore.TextReply("result")))
            assertEquals(ms >= 60_000, wait.deferred.isCancelled)
            assertFalse(wait.succeed(com.autovoice.voicecore.TextReply("duplicate")))
            assertEquals(0 to 0, waits.snapshot())
        }
    }

    @Test fun retryRecordingsSettleOnlyAtOriginalReply() = runTest {
        val dir = listOf("../../", "../", "").map { java.io.File(it + "shared/fixtures/protocol") }
            .first { it.isDirectory }
        for (kind in listOf("voice", "text")) with(Fixture(this, offer = false)) {
            client.connect()
            val wait = bridge.waits.open("original", "retry", if (kind == "text") "retry" else null)
            wait.bind()
            var settlements = 0
            wait.deferred.invokeOnCompletion { settlements++ }
            val frames = JsonParser.parseString(dir.resolve("retry-$kind.json").readText()).asJsonObject["frames"].asJsonArray
            var replied = false
            for (frame in frames.drop(1)) {
                wire.receive(frame.toString())
                runCurrent()
                if (frame.asJsonObject["type"].asString == "reply") replied = true
                assertEquals(if (replied) 1 else 0, settlements)
            }
            assertEquals("once", (wait.deferred.await() as com.autovoice.voicecore.TextReply).text)
            assertEquals(0 to 0, bridge.waits.snapshot())
        }
    }

    @Test fun admissionErrorsLeaveOriginalWaitForItsReply() = runTest {
        for (offer in listOf(false, true)) for (request in listOf(null, "u")) with(Fixture(this, offer)) {
            client.connect()
            val wait = bridge.waits.open("seg", "u", request)
            wait.bind()
            var settlements = 0
            wait.deferred.invokeOnCompletion { settlements++ }
            val ids = if (request == null) "" else ""","requestId":"u""""
            for (code in listOf("BAD_SESSION", "INVALID_REQUEST", "BAD_TEXT_REQUEST",
                    "UNSUPPORTED_CAPABILITY", "DUPLICATE_REQUEST", "DUPLICATE_TURN")) {
                wire.receive("""{"type":"error","payload":{"sessionId":"s","code":"$code"}}""")
            }
            wire.receive("""{"type":"error","payload":{"segmentId":"seg","requestId":"v","code":"BAD_TEXT_REQUEST"}}""")
            wire.receive("""{"type":"error","payload":{"segmentId":"other"$ids,"code":"DUPLICATE_REQUEST"}}""")
            runCurrent()
            assertEquals(0, settlements)
            wire.receive("""{"type":"reply","payload":{"kind":"text","text":"once","segmentId":"seg"$ids}}""")
            runCurrent()
            assertEquals(1, settlements)
            assertEquals("once", (wait.deferred.await() as com.autovoice.voicecore.TextReply).text)
            assertEquals(0 to 0, bridge.waits.snapshot())

            val other = bridge.waits.open("other", "u", request)
            other.bind()
            wire.receive("""{"type":"error","payload":{"segmentId":"other"$ids,"code":"BAD_SESSION"}}""")
            runCurrent()
            assertTrue(other.deferred.isCancelled)
        }
    }

    @Test fun strictTextCorrelation() = runTest {
        for (dual in listOf(false, true)) for (error in listOf(false, true)) with(Fixture(this)) {
            val result = async { runCatching { text.run("r", "test", utteranceId = "u") } }
            runCurrent()
            val s = wire.lastSegment()
            val other = if (dual) async { runCatching { text.run("other", "test") } } else null
            runCurrent()
            val segment = """"segmentId":"$s","""
            val request = """"requestId":"r","""
            val both = segment + request
            fun send(ids: String) {
                wire.receive("""{"type":"reply","payload":{${ids}"kind":"text","text":"ok"}}""")
                wire.receive("""{"type":"error","payload":{${ids}"code":"BUSY"}}""")
            }
            for (bad in listOf("", segment, request, request + """"segmentId":"wrong",""",
                segment + """"requestId":"wrong",""", both + """"utteranceId":"wrong",""",
                both + """"inReplyToEventId":"event",""")) send(bad)
            wire.receive("""{"type":"reply","payload":{"kind":"dialogue","inReplyToEventId":"event"}}""")
            runCurrent()
            assertFalse(result.isCompleted)
            if (error) wire.receive("""{"type":"error","payload":{${both}"code":"BUSY"}}""")
            send(both)
            runCurrent()
            assertTrue(result.isCompleted)
            assertEquals(error, result.await().isFailure)
            if (other != null) {
                assertFalse(other.isCompleted)
                other.cancelAndJoin()
            }
            assertEquals(0 to 0, bridge.waits.snapshot())
        }
    }

    @Test fun pausedTimersCannotAdmitLateBindSendHeadOrProgress() = runTest {
        for (ms in listOf(59_999L, 60_000L, 60_001L)) with(Fixture(this)) {
            var now = 0L
            val ready = CompletableDeferred<Unit>()
            client.connect()
            val channel = GatewayBusinessTextChannel(client, bridge, sender,
                { ready.await() }, { "s" }, {})
            val result = async(TurnWaitOwner(0) { now }) { runCatching { channel.run("r", "text") } }
            runCurrent()
            val head = bridge.waits.open("head", "u", owner = TurnWaitOwner(0) { now })
            val content = bridge.waits.open("stream", "u", owner = TurnWaitOwner(0) { now })
            val send = bridge.waits.open("send", "u", owner = TurnWaitOwner(0) { now })
            send.bind()
            now = 40_000_000_000
            var closed = 0
            val reply = com.autovoice.voicecore.TextReply("head")
            assertTrue(content.beginStream(reply) { closed++ })
            now = ms * 1_000_000
            ready.complete(Unit)
            runCurrent()
            val live = ms < 60_000
            assertEquals(live, wire.sent.any { "text_request" in it })
            assertEquals(live, runCatching { send.activeEpoch() }.isSuccess)
            assertEquals(live, head.beginStream(reply) {})
            assertEquals(live, content.progress())
            assertEquals(if (live) 0 else 1, closed)
            if (live) {
                wire.receive("""{"type":"reply","payload":{"segmentId":"${wire.lastSegment()}","requestId":"r","kind":"text","text":"ok"}}""")
                runCurrent()
                assertTrue(result.isCompleted)
                send.succeed(reply)
                now += 20_000_000_000
                assertFalse(content.end(null))
                assertFalse(head.end(null))
            }
            runCurrent()
            assertEquals(live, result.await().isSuccess)
            assertEquals(1, closed)
            assertEquals(0 to 0, bridge.waits.snapshot())
        }
    }

    @Test fun transportFailureOnlyClearsItsEpoch() = runTest {
        with(Fixture(this)) {
            val a = async { runCatching { text.run("a", "test") } }
            val b = async { runCatching { text.run("b", "test") } }
            runCurrent()
            val old = client.connectionEpoch!! - 1
            val body = JsonParser.parseString("""{"requestId":"b","segmentId":"${wire.lastSegment()}"}""").asJsonObject
            assertNull(bridge.waits.find(body, old))
            bridge.waits.failEpoch(old, GatewayException("old"))
            assertEquals(2 to 0, bridge.waits.snapshot())
            wire.receive("""{"type":"error","payload":{"code":"CONNECTION_FAILED"}}""")
            runCurrent()
            assertTrue(listOf(a, b).all { it.isCompleted && it.await().isFailure })
            assertEquals(0 to 0, bridge.waits.snapshot())
        }
    }

    @Test fun finishedCaptureUsesOriginalClockEvenWhenOwnerAttachesLater() = runTest {
        for (ms in listOf(59_999L, 60_000L, 60_001L)) {
            var now = 0L
            with(Fixture(this, clock = { now })) {
                speech.beginStreamingTurn("u")
                speech.appendStreamingAudio(byteArrayOf(1, 2))
                runCurrent()
                now = 80_000_000_000
                speech.finishStreamingTurn("u") { true }
                val id = requireNotNull(bridge.segmentForTurn("u"))
                now += ms * 1_000_000
                val result = async(TurnWaitOwner(now) { now }) {
                    runCatching { speech.run(byteArrayOf(), "u") }
                }
                runCurrent()
                wire.reply(id)
                runCurrent()
                assertEquals(ms < 60_000, wire.sent.any { "audio_end" in it })
                assertTrue(result.isCompleted)
                assertEquals(ms < 60_000, result.await().isSuccess)
                assertEquals(0, speech.uploadCount)
                assertEquals(0 to 0, bridge.waits.snapshot())
            }
        }
    }

    @Test fun emptyPcmAndPendingDoNotRenewContent() = runTest {
        with(Fixture(this)) {
            client.connect()
            val result = bridge.newReplySlot("s", "u")
            wire.start("s")
            runCurrent()
            val reply = result.await() as StreamingAudioReply
            advanceTimeBy(19_999)
            wire.listener.onBinary(wire, byteArrayOf())
            wire.receive("""{"type":"pending","payload":{"segmentId":"s"}}""")
            runCurrent()
            assertFalse(reply.completion.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(reply.completion.isCancelled)
            assertEquals(0 to 0, bridge.waits.snapshot())
        }
    }

    @Test fun alarmWakesEarlyThenRechecksOwnerClockAndReleasesJobs() = runTest {
        var now = 0L
        val parent = SupervisorJob()
        val registry = TurnWaitRegistry(Fixture(this).client, backgroundScope + parent)
        try {
            val wait = registry.open("s", "u", owner = TurnWaitOwner { now })
            now = 59_999_000_000L
            advanceTimeBy(60_000)
            runCurrent()
            assertFalse(wait.deferred.isCompleted)
            now += 1_000_000
            advanceTimeBy(1)
            runCurrent()
            assertTrue(wait.deferred.isCancelled)
            assertEquals(0 to 0, registry.snapshot())
            assertFalse(parent.children.any())
        } finally {
            parent.cancel()
        }
    }
}
