package com.autovoice.common

import com.autovoice.common.api.ContentOperation
import com.autovoice.common.api.PcmEvent
import com.autovoice.voicecore.GatewayMessage
import com.google.gson.JsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class GatewayStreamDecoderTest {
    private fun message(type: String, body: JsonObject.() -> Unit) =
        GatewayMessage(type, JsonObject().apply(body), connectionEpoch = 7)

    @Test fun newsAndDocumentsHaveIndependentAdmissionRules() {
        val news = message("news_stream") {
            addProperty("utteranceId", "turn")
            addProperty("segmentId", "text-1")
            addProperty("operation", "delta")
            addProperty("seq", 3)
            addProperty("text", "hello")
        }
        assertNull(news.contentFrame())
        news.payload.addProperty("requestId", "turn")
        val frame = requireNotNull(news.contentFrame())
        assertEquals(ContentOperation.DELTA, frame.operation)
        assertEquals(3, frame.sequence)
        assertEquals(7L, frame.connectionEpoch)
        news.payload.addProperty("conversationId", "stale")
        assertNull(news.contentFrame())
        val document = news.copy(type = "document_stream")
        assertNull(document.contentFrame())
        document.payload.addProperty("format", "text/markdown")
        assertEquals("hello", document.contentFrame()?.text)
        document.payload.add("format", JsonObject())
        assertNull(document.contentFrame())
    }

    @Test fun pcmDecodesOnlyMatchingSegmentsAndRejectsMalformedAudio() {
        val sample = message("tts_response") {
            addProperty("segmentId", "id")
            addProperty("mime", "audio/pcm")
            addProperty("seq", 0)
            addProperty("last", false)
            addProperty("dataBase64", "AQI=")
        }
        assertNull(sample.pcmEvent("other"))
        val decoded = sample.pcmEvent("id") as PcmEvent.Samples
        assertArrayEquals(byteArrayOf(1, 2), decoded.bytes)
        assertEquals(7L, decoded.connectionEpoch)
        assertTrue(sample.copy(type = "error").pcmEvent("id") is PcmEvent.Failure)
        for (bad in listOf("AQ==", "!", "A".repeat(21849))) {
            sample.payload.addProperty("dataBase64", bad)
            assertTrue(sample.pcmEvent("id") is PcmEvent.Failure)
        }
        sample.payload.addProperty("last", true)
        assertTrue(sample.pcmEvent("id") is PcmEvent.Failure)
        sample.payload.addProperty("dataBase64", "")
        assertTrue(sample.pcmEvent("id") is PcmEvent.End)
    }
}
