package com.autovoice.tts

import com.autovoice.voicecore.GatewayMessage
import com.google.gson.JsonObject
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PcmReceptionTest {
    private fun frame(seq: Int, last: Boolean = false, id: String = "tts") =
        GatewayMessage("tts_response", JsonObject().apply {
            addProperty("segmentId", id)
            addProperty("seq", seq)
            addProperty("last", last)
            addProperty("mime", "audio/pcm")
            addProperty("dataBase64", if (last) "" else "AQI=")
        })

    @Test fun sixteenFramesFailWithoutStartingPlaybackOrCaching() = runTest {
        val pcm = PcmReception("tts")
        repeat(16) { pcm.accept(frame(it)) }
        pcm.accept(frame(16, true))
        assertTrue(pcm.first.isCancelled)
        assertNull(pcm.cachedAudio("สวัสดี"))
    }

    @Test fun smallFramesPlayBeforeEndAndOnlyFinishedAudioIsCached() = runTest {
        val pcm = PcmReception("tts")
        pcm.accept(frame(0, id = "other"))
        assertFalse(pcm.first.isCompleted)
        pcm.accept(frame(0))
        assertFalse(pcm.first.isCompleted)
        for (seq in 1..159) pcm.accept(frame(seq))
        val audio = pcm.first.await()
        assertArrayEquals(byteArrayOf(1,2), audio.chunks.receive())
        assertFalse(audio.completion.isCompleted)
        assertNull(pcm.cachedAudio("新闻"))
        pcm.accept(frame(160))
        pcm.accept(frame(161, true))
        assertTrue(audio.completion.isCompleted)
        assertArrayEquals(ByteArray(322) { (1 + it % 2).toByte() }, pcm.cachedAudio("新闻")!!.data)
    }

    @Test fun cancelledPrefixCannotStartOrCacheAfterLateFrames() = runTest {
        val pcm = PcmReception("tts")
        pcm.accept(frame(0))
        pcm.fail(kotlinx.coroutines.CancellationException("stop"))
        for (seq in 1..159) pcm.accept(frame(seq))
        pcm.accept(frame(160, true))
        assertTrue(pcm.first.isCancelled)
        assertNull(pcm.cachedAudio("新闻"))
    }

    @Test fun missingFrameRejectsTruncatedAudio() = runTest {
        val pcm = PcmReception("tts")
        repeat(160) { pcm.accept(frame(it)) }
        pcm.accept(frame(161, true))
        assertTrue(pcm.first.await().completion.isCancelled)
        assertNull(pcm.cachedAudio("新闻"))
    }
}
