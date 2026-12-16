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

    @Test fun firstFramePlaysBeforeEndAndOnlyFinishedAudioIsCached() = runTest {
        val pcm = PcmReception("tts")
        pcm.accept(frame(0, id = "other"))
        assertFalse(pcm.first.isCompleted)
        pcm.accept(frame(0))
        val audio = pcm.first.await()
        assertArrayEquals(byteArrayOf(1,2), audio.chunks.receive())
        assertFalse(audio.completion.isCompleted)
        assertNull(pcm.cachedAudio("新闻"))
        pcm.accept(frame(1))
        pcm.accept(frame(2, true))
        assertTrue(audio.completion.isCompleted)
        assertArrayEquals(byteArrayOf(1,2,1,2), pcm.cachedAudio("新闻")!!.data)
    }

    @Test fun missingFrameRejectsTruncatedAudio() = runTest {
        val pcm = PcmReception("tts")
        pcm.accept(frame(0))
        pcm.accept(frame(2, true))
        assertTrue(pcm.first.await().completion.isCancelled)
        assertNull(pcm.cachedAudio("新闻"))
    }
}
