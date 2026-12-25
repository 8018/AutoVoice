package com.autovoice.tts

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
