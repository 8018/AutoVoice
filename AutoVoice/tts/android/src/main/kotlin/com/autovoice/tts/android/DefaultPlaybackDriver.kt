package com.autovoice.tts.android

import com.autovoice.tts.AudioPlayer
import com.autovoice.tts.PlaybackIdentity
import com.autovoice.tts.TtsPlaybackDriver
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.StreamingAudioReply

class DefaultPlaybackDriver(private val player: AudioPlayer) : TtsPlaybackDriver {
    override fun play(reply: AudioReply, identity: PlaybackIdentity) = player.play(reply, identity)
    override suspend fun playStream(reply: StreamingAudioReply, identity: PlaybackIdentity) =
        player.playStream(reply, identity)
    override fun stop() = player.stop()
}

/** Selects the playback implementation for the configured speech channel. */
fun createChannelPlaybackDriver(
    channelId: String,
    player: AudioPlayer,
    ports: PlaybackDriverPorts? = null,
): TtsPlaybackDriver = when (channelId) {
    "iflytek" -> DefaultPlaybackDriver(player)
    "open" -> createOpenPcmPlaybackDriver(requireNotNull(ports) { "Open playback ports are required" })
    else -> error("Unknown playback channel $channelId")
}
