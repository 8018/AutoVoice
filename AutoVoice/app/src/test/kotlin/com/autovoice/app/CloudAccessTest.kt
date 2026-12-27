package com.autovoice.app

import com.autovoice.app.presentation.DemoMode
import com.autovoice.common.invite.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CloudAccessTest {
    private class Device : InviteClient {
        override var deviceId: String? = null
        var activations = 0
        override suspend fun activate(code: String, alias: String): String {
            if (code != "valid") throw InviteException("invite_invalid")
            activations++
            deviceId = "registered"
            return "registered"
        }
        override suspend fun ticket() = VoiceTicket(checkNotNull(deviceId), "single")
        override suspend fun uploadHeaders(method: String, url: String) = UploadHeaders(mapOf("DPoP" to "fresh"))
        override fun clear() { deviceId = null }
    }

    @Test fun activationRestoreConsentAndRevocation() = runBlocking {
        val device = Device()
        val modes = mutableListOf<DemoMode>()
        fun controller() = CloudAccess(this, "https://example.invalid", "", { device }, { modes += it })
        suspend fun CloudAccess.waitForAccess() = withTimeout(3000) { status.first { !it.busy } }
        val first = controller()
        first.select(DemoMode.DEMO_FULL)
        assertTrue(first.waitForAccess().input)
        assertEquals(DemoMode.DEMO_OFFLINE, modes.last())
        first.activate("invalid")
        assertTrue(first.waitForAccess().message.contains("无效"))
        first.activate("valid")
        assertFalse(first.waitForAccess().diagnostic)
        assertEquals(DemoMode.DEMO_FULL, modes.last())
        val config = com.autovoice.voicecore.DemoConfig.fromJson(
            java.io.File("src/${BuildConfig.FLAVOR}/assets/demo-dev.json").readText(),
        )
        val cloud = first.configure(config.copy(cloud = config.cloud.copy(authToken = "legacy"))).cloud
        assertEquals("wss://example.invalid/ws", cloud.gatewayUrl)
        assertEquals("registered", cloud.deviceId)
        assertNull(cloud.authToken)
        first.consent(false, true)
        assertFalse(first.active!!.audio)
        first.consent(true, true)
        assertTrue(first.active!!.audio)
        val initial = first.active!!
        val pending = initial.headers("POST", "https://example.invalid/api/telemetry/events")
        assertTrue(pending.current())
        first.select(DemoMode.DEMO_OFFLINE)
        assertFalse(pending.current())
        assertFalse(initial.diagnostic)
        assertFalse(initial.audio)
        val restored = controller()
        restored.select(DemoMode.DEMO_FULL)
        assertFalse(restored.waitForAccess().input)
        assertEquals(1, device.activations)
        assertEquals("registered", restored.active!!.ticket().deviceId)
        for ((code, hint) in mapOf(
            "QUOTA_EXCEEDED" to "额度", "ACCESS_UNAVAILABLE" to "暂时不可用",
            "service_unavailable" to "暂时不可用", "rate_limited" to "频繁",
            "TOO_MANY_CONNECTIONS" to "连接数量",
        )) {
            val previous = restored.active!!
            restored.consent(true, true)
            val before = modes.size
            previous.error(code)
            previous.error(code)
            val status = withTimeout(3000) { restored.status.first { it.message.contains(hint) } }
            assertFalse(status.input || status.diagnostic || status.audio)
            assertEquals(listOf(DemoMode.DEMO_OFFLINE), modes.drop(before))
            assertNull(restored.active)
            assertTrue(runCatching { previous.ticket() }.isFailure)
            assertEquals("registered", device.deviceId)
            restored.select(DemoMode.DEMO_FULL)
            assertFalse(restored.waitForAccess().input)
            previous.error("DEVICE_REVOKED")
            yield()
            assertEquals("registered", restored.active!!.ticket().deviceId)
            assertEquals(1, device.activations)
        }
        restored.active!!.error("DEVICE_REVOKED")
        withTimeout(3000) { restored.status.first { it.input } }
        assertNull(device.deviceId)
        assertNull(restored.active)
        assertEquals(DemoMode.DEMO_OFFLINE, modes.last())
    }

    @Test fun noOfficialRequestFromOfflineOrSelfHosted() = runBlocking {
        for (gateway in listOf("", "ws://localhost/ws")) {
            val modes = mutableListOf<DemoMode>()
            val access = CloudAccess(this, "", gateway, { error("no invite client") }, { modes += it })
            access.select(DemoMode.DEMO_OFFLINE)
            access.select(DemoMode.DEMO_FULL)
            assertEquals(if (gateway.isBlank()) DemoMode.DEMO_OFFLINE else DemoMode.DEMO_FULL, modes.last())
        }
    }
}
