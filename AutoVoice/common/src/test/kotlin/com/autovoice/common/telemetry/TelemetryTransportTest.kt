package com.autovoice.common.telemetry

import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TelemetryTransportTest {
    @Test fun `shared HTTP transport preserves routes payloads and status codes`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = OkHttpClient()
            try {
                val transport = TelemetryTransport.create(client, server.url("/base/").toString())
                server.enqueue(MockResponse().setResponseCode(204))
                val event = TelemetryEventPayload("vad", 1, "info", emptyMap())
                val round = TelemetryRoundPayload("turn", "session", "device", "local", 1, 2, listOf(event))
                assertEquals(204, transport.postRound(round))
                val posted = server.takeRequest()
                assertEquals("/base/api/telemetry/round", posted.path)
                val json = JsonParser.parseString(posted.body.readUtf8()).asJsonObject
                assertEquals("turn", json["utteranceId"].asString)
                assertEquals("vad", json["events"].asJsonArray[0].asJsonObject["stage"].asString)

                server.enqueue(MockResponse().setResponseCode(503))
                assertEquals(503, transport.postEvents(TelemetryEventBatch("turn", listOf(event))))
                assertEquals("/base/api/telemetry/events", server.takeRequest().path)

                server.enqueue(MockResponse().setResponseCode(204))
                assertEquals(204, transport.postAudio("turn", null, "pcm-data".toByteArray()))
                val upload = server.takeRequest()
                assertEquals("/base/api/telemetry/audio", upload.path)
                assertTrue(upload.body.readUtf8().contains("pcm-data"))
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    @Test fun `v2 ingest posts gzip envelope to prefixed endpoint and can send plain JSON`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = OkHttpClient()
            try {
                val transport = TelemetryTransport.create(client, server.url("/base/").toString())
                val envelope = TelemetryEnvelopeV2(
                    deviceId = "device-1",
                    appFlavor = "open",
                    events = listOf(
                        TelemetryEventV2(
                            eventUid = "turn-1:client:0", turnId = "turn-1", stage = "execute",
                            eventEpochMs = 1L, payload = mapOf("result" to "applied"),
                        ),
                    ),
                )
                server.enqueue(MockResponse().setResponseCode(202))
                assertEquals(202, transport.postEnvelope(envelope))
                val gzip = server.takeRequest()
                assertEquals("/base/api/v2/telemetry/ingest", gzip.path)
                assertEquals("gzip", gzip.getHeader("Content-Encoding"))
                val body = ByteArrayOutputStream().also { output ->
                    GZIPInputStream(gzip.body.readByteArray().inputStream()).use { it.copyTo(output) }
                }.toString("UTF-8")
                val json = JsonParser.parseString(body).asJsonObject
                assertEquals(2, json["schemaVersion"].asInt)
                assertEquals("turn-1:client:0", json["events"].asJsonArray[0].asJsonObject["eventUid"].asString)
                assertEquals("turn-1", json["events"].asJsonArray[0].asJsonObject["turnId"].asString)

                server.enqueue(MockResponse().setResponseCode(202))
                assertEquals(202, transport.postEnvelope(envelope, gzip = false))
                val plain = server.takeRequest()
                assertEquals("/base/api/v2/telemetry/ingest", plain.path)
                assertNull(plain.getHeader("Content-Encoding"))
                assertTrue(plain.body.readUtf8().contains("\"schemaVersion\":2"))
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }
}
