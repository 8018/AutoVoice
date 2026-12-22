package com.autovoice.tts

import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.AudioStreamEnd
import com.autovoice.voicecore.GatewayMessage
import com.autovoice.voicecore.StreamingAudioReply
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel

/** One negotiated 16 kHz mono PCM stream. Never block the shared gateway dispatcher. */
internal class PcmReception(private val id: String) {
    private val chunks = Channel<ByteArray>(1024)
    private val end = CompletableDeferred<AudioStreamEnd>()
    val first = CompletableDeferred<StreamingAudioReply>()
    private val cache = ByteArrayOutputStream()
    private var expected = 0
    private var complete = false

    @Synchronized fun accept(message: GatewayMessage) {
        val p = message.payload
        if (end.isCompleted || p["segmentId"]?.takeIf { it.isJsonPrimitive }?.asString != id) return
        try {
            check(message.type == "tts_response") { "语音合成失败，请查看文字回复" }
            check(p["mime"].asString == "audio/pcm" && p["seq"].asInt == expected) { "invalid PCM sequence" }
            val encoded = p["dataBase64"].asString
            if (p["last"].asBoolean) {
                check(expected > 0 && encoded.isEmpty()) { "invalid PCM end" }
                check(cache.size() >= MIN_SPEECH_BYTES) { "合成语音过短，请查看文字回复" }
                complete = true
                chunks.close()
                end.complete(AudioStreamEnd())
                return
            }
            require(encoded.length in 1..21848)
            val bytes = Base64.getDecoder().decode(encoded)
            require(bytes.size in 2..16384 && bytes.size % 2 == 0 && cache.size() + bytes.size <= 8_388_608)
            check(chunks.trySend(bytes).isSuccess) { "PCM buffer full" }
            cache.write(bytes)
            expected++
            if (!first.isCompleted && cache.size() >= MIN_SPEECH_BYTES) {
                first.complete(StreamingAudioReply("audio/pcm", 16000, 1, "pcm_s16le", chunks, end))
            }
        } catch (error: Exception) {
            fail(error)
        }
    }

    @Synchronized fun fail(error: Throwable) {
        if (end.isCompleted) return
        first.completeExceptionally(error)
        chunks.cancel(CancellationException("PCM transfer stopped", error))
        end.completeExceptionally(error)
    }

    @Synchronized fun cachedAudio(text: String): AudioReply? =
        if (complete) AudioReply("audio/pcm", cache.toByteArray(), text) else null
}
