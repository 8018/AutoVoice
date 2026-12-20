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
    @Test fun hardDeadlineIncludesOpeningAndFinishedCapture() = runTest {
        val client = GatewayClient("ws://test", GatewaySocketTransport { _, _ -> error("unexpected open") })
        val bridge = GatewayBridge(client, backgroundScope)
        val sender = GatewayProtocolSender(client)
        val text = GatewayBusinessTextChannel(client, bridge, sender, { awaitCancellation() }, { "s" }, {})
        val voice = GatewayBusinessSpeechChannel(client, bridge, sender, backgroundScope,
            { awaitCancellation() }, { "s" }, { null }, { _, _ -> }, {})
        val a = async { runCatching { text.run("a", "test") } }
        val b = async { runCatching { voice.run(ByteArray(32_000), "b") } }
        voice.beginStreamingTurn("c")
        voice.finishStreamingTurn("c")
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
        override fun send(bytes: ByteArray) = !reject
        override fun close(code: Int, reason: String) = true
        override fun cancel() {}
        fun start(s: String) = receive("""{"type":"audio_reply_start","payload":{"segmentId":"$s","mime":"audio/pcm","sampleRate":16000,"channels":1,"encoding":"pcm"}}""")
        fun terminal(s: String, u: String, extra: String = "") =
            receive("""{"type":"turn_terminal","payload":{"segmentId":"$s","utteranceId":"$u","reason":"SUPERSEDED"$extra}}""")
        fun reply(s: String) = receive("""{"type":"reply","payload":{"kind":"text","text":"ok","segmentId":"$s"}}""")
        fun lastSegment() = JsonParser.parseString(sent.last()).asJsonObject["payload"].asJsonObject.id("segmentId")!!
    }

    private inner class Fixture(scope: CoroutineScope, offer: Boolean = true, navigation: Boolean = false) {
        lateinit var wire: Wire
        val client = GatewayClient("ws://test", GatewaySocketTransport { _, listener ->
            Wire(listener).also { wire = it }
        }, turnTerminal = offer, navigationProposals = navigation)
        val bridge = GatewayBridge(client, scope)
        val sender = GatewayProtocolSender(client)
        val text = GatewayBusinessTextChannel(client, bridge, sender, { client.connect() }, { "s" }, {})
        val speech = GatewayBusinessSpeechChannel(client, bridge, sender, scope, { client.connect() },
            { "s" }, { null }, { _, _ -> }, {})
    }

    @Test fun textNeedsThreeIdsAndOnlyExplicitCancellationSendsCancel() = runTest {
        with(Fixture(backgroundScope)) {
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
        with(Fixture(backgroundScope, offer = false)) {
            val a = async { runCatching { text.run("a", "test") } }
            runCurrent()
            assertFalse(wire.sent.first().contains("turn_terminal_v1"))
            val s = wire.lastSegment()
            wire.terminal(s, "a", ""","requestId":"a"""")
            val b = async { text.run("b", "test") }
            advanceTimeBy(20_001)
            wire.reply(wire.lastSegment())
            runCurrent()
            assertTrue(b.isCompleted)
            repeat(2) {
                wire.receive("""{"type":"pending","payload":{"segmentId":"$s"}}""")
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
        with(Fixture(backgroundScope)) {
            val tts = bridge.newTtsSlot("tts-1")
            client.connect()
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
        with(Fixture(backgroundScope)) {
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
        with(Fixture(backgroundScope, navigation = true)) {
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
        with(Fixture(backgroundScope)) {
            for (earlyHead in listOf(false, true)) {
                val id = "old-$earlyHead"
                speech.beginStreamingTurn(id)
                speech.appendStreamingAudio(ByteArray(32_000))
                speech.finishStreamingTurn(id)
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
        with(Fixture(backgroundScope)) {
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
                    speech.finishStreamingTurn("b$i")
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
            wire.reply(wire.lastSegment())
            runCurrent()
            assertTrue(next.isCompleted && !next.isCancelled)
        }
    }

    @Test fun earlyFinishedUploadDoesNotReplayAndContentMappingSurvivesReply() = runTest {
        with(Fixture(backgroundScope)) {
            speech.beginStreamingTurn("old")
            speech.appendStreamingAudio(ByteArray(32_000))
            speech.finishStreamingTurn("old")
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
            speech.finishStreamingTurn("new")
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
        val registry = Fixture(backgroundScope).bridge.waits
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
        with(Fixture(backgroundScope, navigation = true)) {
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
}
