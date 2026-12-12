package com.autovoice.tts.android

import com.autovoice.tts.AudioPlayer
import com.autovoice.tts.PlaybackIdentity
import com.autovoice.tts.TtsPlaybackDriver
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voicecore.health.ComponentUpdate
import com.autovoice.voicecore.health.initializationError

internal class DefaultPlaybackDriver(private val player: AudioPlayer) : TtsPlaybackDriver {
    override fun play(reply: AudioReply, identity: PlaybackIdentity) = player.play(reply, identity)
    override suspend fun playStream(reply: StreamingAudioReply, identity: PlaybackIdentity) =
        player.playStream(reply, identity)
    override fun stop() = player.stop()
}

fun createPlaybackDriver(ports: PlaybackDriverPorts): TtsPlaybackDriver {
    val reporter = ports.playbackReporter
    val token = reporter.start("create")
    val player = try {
        TtsPlayer(ports.context, onPlayEvent = ports.events).also {
            reporter.report(token, ComponentUpdate.ready())
        }
    } catch (failure: Throwable) {
        reporter.report(token, ComponentUpdate.failed(initializationError(failure)))
        AudioPlayer.unavailable
    }
    return DefaultPlaybackDriver(player)
}
