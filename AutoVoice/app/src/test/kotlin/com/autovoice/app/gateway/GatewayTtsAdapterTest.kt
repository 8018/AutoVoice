package com.autovoice.app.gateway

import com.autovoice.common.GatewayBridge
import com.autovoice.common.GatewayProtocolSender
import com.autovoice.common.api.TtsGatewayPort
import com.autovoice.common.ttsGatewayPort
import com.autovoice.gatewayclient.GatewayClientFactory
import com.autovoice.tts.GatewayTtsSynthesizer
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class GatewayTtsAdapterTest {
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
}
