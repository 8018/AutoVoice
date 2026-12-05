package com.autovoice.tts

import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.StreamingAudioReply
import java.io.ByteArrayOutputStream

/** Audio playback port supporting both buffered and streaming replies. */
fun interface AudioPlayer {
    fun play(reply: AudioReply)
    fun play(reply: AudioReply, identity: PlaybackIdentity) = play(reply)
    suspend fun playStream(
        reply: StreamingAudioReply,
        identity: PlaybackIdentity,
    ) = playStream(reply)
    fun stop() = Unit

    suspend fun playStream(reply: StreamingAudioReply) {
        val pcm = ByteArrayOutputStream()
        for (chunk in reply.chunks) pcm.write(chunk)
        val end = reply.completion.await()
        play(AudioReply("audio/pcm", pcm.toByteArray(), end.speakText, end.intent, end.asrText))
    }

    companion object {
        val unavailable: AudioPlayer = object : AudioPlayer {
            override fun play(reply: AudioReply): Unit = error("playback unavailable")
            override suspend fun playStream(reply: StreamingAudioReply): Unit = error("playback unavailable")
        }
    }
}
