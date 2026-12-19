package com.autovoice.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TelemetryBaseUrlTest {
    @Test
    fun `ws and wss map to http and https and trailing ws is removed`() {
        assertEquals("http://10.0.2.2:8080", telemetryBaseUrl("ws://10.0.2.2:8080/ws"))
        assertEquals("https://voice.example.com", telemetryBaseUrl("wss://voice.example.com/ws"))
        assertEquals("http://10.0.2.2:8080", telemetryBaseUrl("ws://10.0.2.2:8080/ws/"))
    }

    @Test
    fun `path base is preserved while deriving telemetry url`() {
        assertEquals("https://voice.example.com/api", telemetryBaseUrl("wss://voice.example.com/api/ws"))
        assertEquals("http://host:9000/prefix/base", telemetryBaseUrl("ws://host:9000/prefix/base/ws"))
        assertEquals("https://host/base", telemetryBaseUrl("https://host/base/ws"))
        assertEquals("https://host/base", telemetryBaseUrl("https://host/base"))
    }
}
