package com.autovoice.app

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TelemetryTokenInterceptorTest {
    @Test
    fun `configured token is sent as X-Telemetry-Token header`() {
        MockWebServer().use { server ->
            server.start()
            val client = OkHttpClient.Builder()
                .apply { telemetryTokenInterceptor("telemetry-secret")?.let(::addInterceptor) }
                .build()
            try {
                server.enqueue(MockResponse().setResponseCode(202))
                val request = Request.Builder()
                    .url(server.url("/api/v2/telemetry/ingest"))
                    .post("{}".toRequestBody("application/json".toMediaType()))
                    .build()
                client.newCall(request).execute().use { assertEquals(202, it.code) }
                val recorded = server.takeRequest()
                assertEquals("telemetry-secret", recorded.getHeader("X-Telemetry-Token"))
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun `blank token installs no interceptor`() {
        assertNull(telemetryTokenInterceptor(null))
        assertNull(telemetryTokenInterceptor(""))
        assertNull(telemetryTokenInterceptor("   "))
    }
}
