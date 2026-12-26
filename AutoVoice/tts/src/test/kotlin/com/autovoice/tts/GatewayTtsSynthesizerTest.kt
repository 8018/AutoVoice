package com.autovoice.tts

import com.autovoice.common.api.TtsGatewayPort
import com.autovoice.common.api.GatewayTransportException
import com.autovoice.common.api.PcmEvent
import com.autovoice.common.api.SpeechSubscription
import com.autovoice.common.GatewayBridge
import com.autovoice.common.GatewayProtocolSender
import com.autovoice.common.ttsGatewayPort
import com.autovoice.gatewayclient.GatewayClientFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import com.autovoice.voicecore.AudioReply
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class GatewayTtsSynthesizerTest {
    private class Stream(private val mode: String) : TtsGatewayPort {
        var unregisters = 0
        var closes = 0
        var sends = 0
        private lateinit var frames: (PcmEvent) -> Unit
        lateinit var disconnect: () -> Unit
        override val supportsPcmTts = true
        override suspend fun ensureReady() = Unit
        override fun requireEpoch() = 7L
        override fun onPcm(segmentId: String, listener: (PcmEvent) -> Unit): SpeechSubscription {
            frames = listener
            return SpeechSubscription { unregisters++ }
        }
        override fun onEpochClosed(epoch: Long, onClosed: (Long, Throwable) -> Unit): AutoCloseable {
            disconnect = { onClosed(epoch, GatewayTransportException("retired")) }
            if (mode == "throw") throw GatewayTransportException("retired during registration")
            if (mode == "register") disconnect()
            return AutoCloseable { closes++ }
        }
        override fun sendPcmTtsRequest(text: String, ttsId: String, turnId: String?, epoch: Long) {
            sends++
            frames(PcmEvent.Samples(epoch - 1, ttsId, 0, ByteArray(MIN_SPEECH_BYTES)))
            frames(PcmEvent.Samples(epoch, ttsId, 0, ByteArray(MIN_SPEECH_BYTES)))
            if (mode == "first") disconnect()
        }
        override suspend fun requestAudioTts(text: String, ttsId: String, turnId: String?, epoch: Long): AudioReply =
            error("unexpected WAV request")
    }

    @Test fun retiredPcmRegistrationAndFirstFrameCannotStartPlayback() = runTest {
        for (mode in listOf("throw", "register", "first")) {
            val port = Stream(mode)
            val result = runCatching {
                GatewayTtsSynthesizer(port).synthesizeForPlayback("text", "turn") { error("retired playback") }
            }
            if (mode == "throw") assertEquals(GatewayTransportException::class, result.exceptionOrNull()!!::class)
            else assertNull(result.getOrThrow())
            assertEquals(if (mode == "throw") 0 else 1, port.closes)
            assertEquals(if (mode == "first") 1 else 0, port.sends)
            assertEquals(1, port.unregisters)
        }
    }

    @Test fun firstFrameCancellationAndDisconnectReleaseBothHandlesOnce() = runTest {
        for (cancelFirst in listOf(true, false)) {
            val port = Stream("play")
            val playing = CompletableDeferred<Unit>()
            val job = async {
                GatewayTtsSynthesizer(port).synthesizeForPlayback("text", "turn") {
                    playing.complete(Unit)
                    awaitCancellation()
                }
            }
            playing.await()
            if (cancelFirst) job.cancel()
            port.disconnect()
            job.cancelAndJoin()
            assertEquals(1, port.closes)
            assertEquals(1, port.unregisters)
        }
    }

    @Test
    fun `full news audio can arrive after the old five second limit`() = runTest {
        val audio = AudioReply("audio/wav", ByteArray(1_581_934), "深圳新闻")
        val reply = awaitGatewayAudio({ delay(200) }) {
            delay(2_609)
            delay(3_000)
            audio
        }
        assertEquals(audio, reply)
        assertEquals(5_809L, testScheduler.currentTime)
    }

    @Test
    fun `request deadline includes connection and transfer`() = runTest {
        assertNull(awaitGatewayAudio({ delay(2_000) }) { awaitCancellation() })
        assertEquals(15_000L, testScheduler.currentTime)
    }

    // Keep the real adapter and bridge. Only the epoch read predates the disconnect.
    private fun TestScope.disconnectedAfterEpochRead(): GatewayTtsSynthesizer {
        val client = GatewayClientFactory.create("ws://localhost", null, null)
        val adapter = ttsGatewayPort(GatewayBridge(client, backgroundScope), GatewayProtocolSender(client)) {}
        return GatewayTtsSynthesizer(object : TtsGatewayPort by adapter {
            override val supportsPcmTts = false
            override fun requireEpoch() = 42L
        })
    }

    @Test
    fun `epoch retired before slot creation returns no audio`() = runTest {
        assertNull(disconnectedAfterEpochRead().synthesize("hello", "turn"))
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun `non PCM playback also rejects retired epoch without playing`() = runTest {
        assertNull(disconnectedAfterEpochRead().synthesizeForPlayback("hello", "turn") { error("unexpected audio") })
        assertEquals(0L, testScheduler.currentTime)
    }

    private fun TestScope.synthesizer(ensureReady: suspend () -> Unit): TtsSynthesizer {
        val client = GatewayClientFactory.create("ws://localhost", null, null)
        return GatewayTtsSynthesizer(
            ttsGatewayPort(
                GatewayBridge(client, backgroundScope),
                GatewayProtocolSender(client),
                ensureReady,
            ),
        )
    }

    @Test
    fun `connection readiness consumes the synthesis time budget`() = runTest {
        val tts = synthesizer { awaitCancellation() }
        assertNull(tts.synthesize("hello", "turn-1"))
        assertEquals(5_000L, testScheduler.currentTime)
    }

    @Test
    fun `caller cancellation propagates while waiting for readiness`() = runTest {
        val waiting = CompletableDeferred<Unit>()
        val tts = synthesizer {
            waiting.complete(Unit)
            awaitCancellation()
        }
        var returnedNormally = false
        val request = async {
            tts.synthesize("hello", "turn-1")
            returnedNormally = true
        }
        waiting.await()
        request.cancelAndJoin()
        assertFalse(returnedNormally)
        assertEquals(0L, testScheduler.currentTime)
    }
}
