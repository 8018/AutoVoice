package com.autovoice.tts
import com.autovoice.tts.api.*

import com.autovoice.common.api.GatewayTransportException
import com.autovoice.common.api.TtsGatewayPort
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.StreamingAudioReply
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID
import kotlinx.coroutines.withTimeoutOrNull

/** Independent TTS request/response correlation over the shared gateway connection. */
class GatewayTtsSynthesizer(
    private val port: TtsGatewayPort,
) : TtsSynthesizer {
    override suspend fun synthesizeForPlayback(
        text: String, turnId: String, play: suspend (StreamingAudioReply) -> Unit,
    ): AudioReply? {
        val started = System.nanoTime()
        val epoch = try {
            withTimeoutOrNull(5_000L) { port.ensureReady(); port.requireEpoch() } ?: return null
        } catch (_: GatewayTransportException) {
            return null
        }
        val remaining = PlaybackTimeouts.SYNTHESIS_AND_DOWNLOAD_MS - (System.nanoTime() - started) / 1_000_000
        if (!port.supportsPcmTts) return try {
            withTimeoutOrNull(remaining) { request(text, turnId, epoch) }
        } catch (_: GatewayTransportException) {
            null
        }
        return coroutineScope {
            val id = UUID.randomUUID().toString()
            val pcm = PcmReception(id)
            val listener = port.onPcm(id) {
                if (it.connectionEpoch == epoch) pcm.accept(it)
            }
            val disconnected = java.util.concurrent.atomic.AtomicBoolean()
            val deadline = launch {
                delay(remaining)
                pcm.fail(IllegalStateException("PCM transfer timeout"))
            }
            var hook: AutoCloseable? = null
            try {
                hook = port.onEpochClosed(epoch) { _, error ->
                    disconnected.set(true)
                    pcm.fail(error)
                }
                if (disconnected.get()) return@coroutineScope null
                port.sendPcmTtsRequest(text, id, turnId.takeIf(String::isNotBlank), epoch = epoch)
                // Don't signal playback STARTED until actual PCM has arrived.
                val reply = pcm.first.await()
                if (port.requireEpoch() != epoch || disconnected.get()) return@coroutineScope null
                currentCoroutineContext().ensureActive()
                play(reply)
                pcm.cachedAudio(text)
            } finally {
                deadline.cancel()
                try {
                    hook?.close()
                } finally {
                    try {
                        listener.unregister()
                    } finally {
                        pcm.fail(IllegalStateException("PCM playback stopped"))
                    }
                }
            }
        }
    }

    override suspend fun synthesize(text: String, turnId: String): AudioReply? {
        return try {
            awaitGatewayAudio(port::ensureReady) { request(text, turnId, port.requireEpoch()) }
        } catch (_: GatewayTransportException) {
            null
        }
    }

    private suspend fun request(text: String, turnId: String, epoch: Long): AudioReply {
        val ttsId = UUID.randomUUID().toString()
        return port.requestAudioTts(text, ttsId, turnId.takeIf(String::isNotBlank), epoch)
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
