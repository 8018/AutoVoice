package com.autovoice.tts

import com.autovoice.common.GatewayBridge
import com.autovoice.common.GatewayProtocolSender
import com.autovoice.gatewayclient.GatewayException
import com.autovoice.voicecore.AudioReply
import java.util.UUID
import kotlinx.coroutines.withTimeoutOrNull

/** Independent TTS request/response correlation over the shared gateway connection. */
class GatewayTtsSynthesizer(
    private val bridge: GatewayBridge,
    private val protocol: GatewayProtocolSender,
    private val ensureReady: suspend () -> Unit,
) : TtsSynthesizer {
    override suspend fun synthesize(text: String, turnId: String): AudioReply? {
        val ttsId = UUID.randomUUID().toString()
        val slot = bridge.newTtsSlot(ttsId, turnId)
        return try {
            awaitGatewayAudio(ensureReady) {
                protocol.tts(text, ttsId, turnId.takeIf(String::isNotBlank))
                slot.await()
            }
        } catch (_: GatewayException) {
            null
        } finally {
            bridge.clearTtsSlot(slot)
        }
    }

}

internal suspend fun awaitGatewayAudio(
    ensureReady: suspend () -> Unit,
    request: suspend () -> AudioReply,
): AudioReply? = withTimeoutOrNull(PlaybackTimeouts.SYNTHESIS_AND_DOWNLOAD_MS) {
    // A disconnected socket should still fail quickly. Connection time counts towards the total.
    val ready = withTimeoutOrNull(5_000L) { ensureReady() }
    if (ready == null) null else request()
}
