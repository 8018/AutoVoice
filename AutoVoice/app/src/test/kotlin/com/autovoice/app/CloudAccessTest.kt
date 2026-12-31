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
        var ticketError: String? = null
        var uploadError: String? = null
        override suspend fun activate(code: String, alias: String): String {
            if (code != "valid") throw InviteException("invite_invalid")
            activations++
            deviceId = "registered"
            return "registered"
        }
        override suspend fun ticket(): VoiceTicket {
            ticketError?.let { throw InviteException(it) }
            return VoiceTicket(checkNotNull(deviceId), "single")
        }
        override suspend fun uploadHeaders(method: String, url: String): UploadHeaders {
            uploadError?.let { throw InviteException(it) }
            return UploadHeaders(mapOf("DPoP" to "fresh"))
        }
        override fun clear() { deviceId = null }
    }

    private suspend fun CoroutineScope.online(device: Device): CloudAccess {
        device.deviceId = "registered"
        val access = CloudAccess(this, "https://example.invalid", "", { device }, {})
        access.select(DemoMode.DEMO_FULL)
        withTimeout(3000) { access.status.first { !it.busy } }
        return access
    }

    @Test fun diagnosticNetworkFailureDoesNotReportVoiceOffline() = runBlocking {
        val device = Device().apply { uploadError = "network_error" }
        val access = online(device)
        access.consent(true, false)
        val session = checkNotNull(access.active)
        val failure = runCatching { session.headers("POST", "https://example.invalid/api/telemetry/events") }
        assertEquals("network_error", (failure.exceptionOrNull() as InviteException).code)
        yield()
        assertTrue(access.status.value.message.isBlank(), access.status.value.message)
        assertSame(session, access.active)
        assertTrue(access.status.value.diagnostic)
    }

    @Test fun gatewayReadyClearsOnlyTheRecoveredVoiceFailureAndKeepsConsent() = runBlocking {
        val device = Device().apply { ticketError = "network_error" }
        val access = online(device)
        val session = checkNotNull(access.active)
        access.consent(true, true)
        val failure = runCatching { session.ticket() }
        assertEquals("network_error", (failure.exceptionOrNull() as InviteException).code)
        yield()
        val warning = access.status.value.message
        assertTrue(warning.contains("网络"))
        device.ticketError = null
        session.ticket()
        yield()
        assertEquals(warning, access.status.value.message, "A ticket alone does not complete the handshake")
        session.gatewayReady()
        yield()
        assertTrue(access.status.value.message.isBlank(), access.status.value.message)
        assertSame(session, access.active)
        assertTrue(access.status.value.diagnostic && access.status.value.audio)
        session.error("NETWORK_ERROR")
        yield()
        assertEquals(warning, access.status.value.message)
    }

    @Test fun retiredGatewayCannotClearNewSessionsErrorAndReadyCannotHideRevocation() = runBlocking {
        val access = online(Device())
        val old = checkNotNull(access.active)
        access.select(DemoMode.DEMO_OFFLINE)
        access.select(DemoMode.DEMO_FULL)
        withTimeout(3000) { access.status.first { !it.busy } }
        val current = checkNotNull(access.active)
        current.error("NETWORK_ERROR")
        old.gatewayReady()
        yield()
        assertTrue(access.status.value.message.contains("网络"))
        current.error("BAD_AUTH")
        yield()
        val authError = access.status.value.message
        assertTrue(authError.contains("授权"))
        current.gatewayReady()
        yield()
        assertEquals(authError, access.status.value.message)
        current.error("DEVICE_REVOKED")
        withTimeout(3000) { access.status.first { it.input } }
        current.gatewayReady()
        yield()
        assertTrue(access.status.value.input && access.status.value.message.contains("失效"))
        assertNull(access.active)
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
