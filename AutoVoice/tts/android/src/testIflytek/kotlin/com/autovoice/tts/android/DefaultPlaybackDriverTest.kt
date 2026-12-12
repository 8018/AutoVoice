package com.autovoice.tts.android

import com.autovoice.tts.AudioPlayer
import com.autovoice.tts.PlaybackIdentity
import com.autovoice.voicecore.AudioReply
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DefaultPlaybackDriverTest {
    @Test
    fun `iFlytek playback driver preserves playback identity and stop`() {
        var observed: PlaybackIdentity? = null
        var stopped = false
        val player = object : AudioPlayer {
            override fun play(reply: AudioReply) { error("identity missing") }
            override fun play(reply: AudioReply, identity: PlaybackIdentity) { observed = identity }
            override fun stop() { stopped = true }
        }
        val driver = DefaultPlaybackDriver(player)
        val identity = PlaybackIdentity("turn", "playback")
        driver.play(AudioReply("audio/pcm", byteArrayOf(1)), identity)
        assertEquals(identity, observed)
        driver.stop()
        assertTrue(stopped)
    }
}
