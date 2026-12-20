package com.autovoice.tts

import com.autovoice.common.GatewayBridge
import com.autovoice.common.GatewayProtocolSender
import com.autovoice.gatewayclient.GatewayException
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.StreamingAudioReply
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID
import kotlinx.coroutines.withTimeoutOrNull

/** Independent TTS request/response correlation over the shared gateway connection. */
class GatewayTtsSynthesizer(
    private val bridge: GatewayBridge,
    private val protocol: GatewayProtocolSender,
    private val ensureReady: suspend () -> Unit,
) : TtsSynthesizer {
    override suspend fun synthesizeForPlayback(
        text: String, turnId: String, play: suspend (StreamingAudioReply) -> Unit,
    ): AudioReply? {
        val started = System.nanoTime()
        val epoch = try {
            withTimeoutOrNull(5_000L) { ensureReady(); bridge.requireEpoch() } ?: return null
        } catch (_: GatewayException) {
            return null
        }
        val remaining = PlaybackTimeouts.SYNTHESIS_AND_DOWNLOAD_MS - (System.nanoTime() - started) / 1_000_000
        if (!protocol.supportsPcmTts) return try {
            withTimeoutOrNull(remaining) { request(text, turnId, epoch) }
        } catch (_: GatewayException) {
            null
        }
        return coroutineScope {
            val id = UUID.randomUUID().toString()
            val pcm = PcmReception(id)
            val listener = bridge.register(setOf("tts_response", "error")) {
                if (it.connectionEpoch == epoch) pcm.accept(it)
            }
            val hook = bridge.onEpochClosed(epoch) { _, error -> pcm.fail(error) }
            val deadline = launch {
                delay(remaining)
                pcm.fail(IllegalStateException("PCM transfer timeout"))
            }
            try {
                protocol.tts(text, id, turnId.takeIf(String::isNotBlank), stream = true, epoch = epoch)
                // Don't signal playback STARTED until actual PCM has arrived.
                val reply = pcm.first.await()
                if (bridge.requireEpoch() != epoch) return@coroutineScope null
                play(reply)
                pcm.cachedAudio(text)
            } finally {
                deadline.cancel()
                hook.close()
                listener.unregister()
                pcm.fail(IllegalStateException("PCM playback stopped"))
            }
        }
    }

    override suspend fun synthesize(text: String, turnId: String): AudioReply? {
        return try {
            awaitGatewayAudio(ensureReady) { request(text, turnId, bridge.requireEpoch()) }
        } catch (_: GatewayException) {
            null
        }
    }

    private suspend fun request(text: String, turnId: String, epoch: Long): AudioReply {
        val ttsId = UUID.randomUUID().toString()
        val slot = bridge.newTtsSlot(ttsId, turnId, epoch)
        return try {
            protocol.tts(text, ttsId, turnId.takeIf(String::isNotBlank), epoch = epoch)
            slot.await()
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
