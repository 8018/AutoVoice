package com.autovoice.tts

import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.AudioStreamEnd
import com.autovoice.common.api.PcmEvent
import com.autovoice.voicecore.StreamingAudioReply
import java.io.ByteArrayOutputStream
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

    @Synchronized fun accept(message: PcmEvent) {
        if (end.isCompleted || message.segmentId != id) return
        try {
            when (message) {
                is PcmEvent.Failure -> return fail(message.error)
                is PcmEvent.End -> {
                    check(expected > 0 && message.sequence == expected) { "invalid PCM end" }
                    check(cache.size() >= MIN_SPEECH_BYTES) { "合成语音过短，请查看文字回复" }
                    complete = true
                    chunks.close()
                    end.complete(AudioStreamEnd())
                    return
                }
                is PcmEvent.Samples -> check(message.sequence == expected) { "invalid PCM sequence" }
            }
            val bytes = message.bytes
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
