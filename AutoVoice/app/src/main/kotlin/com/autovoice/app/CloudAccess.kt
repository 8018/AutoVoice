package com.autovoice.app

import com.autovoice.app.presentation.DemoMode
import com.autovoice.common.invite.InviteClient
import com.autovoice.common.invite.InviteException
import com.autovoice.common.invite.UploadHeaders
import com.autovoice.common.invite.inviteOrigin
import com.autovoice.common.telemetry.TelemetryClient
import com.autovoice.voicecore.DemoConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal data class CloudStatus(
    private val notice: String = "",
    val sessionError: String? = null,
    val input: Boolean = false,
    val busy: Boolean = false,
    val diagnostic: Boolean = false,
    val audio: Boolean = false,
) {
    val message get() = sessionError?.let(::accessHint) ?: notice
}

/** Owned by the voice runtime. Consent lasts only until the online session ends. */
internal class CloudAccess(
    private val scope: CoroutineScope,
    private val origin: String,
    private val selfHosted: String,
    private val create: () -> InviteClient,
    private val switch: (DemoMode) -> Unit,
) {
    val status = MutableStateFlow(CloudStatus())
    private var client: InviteClient? = null
    @Volatile var active: CloudSession? = null
        private set

    fun select(mode: DemoMode) {
        if (status.value.busy) return
        if (mode == DemoMode.DEMO_OFFLINE) {
            offline(CloudStatus())
        } else if (active != null) {
            switch(mode)
        } else if (selfHosted.isNotEmpty()) {
            online(null)
        } else if (origin.isEmpty()) {
            offline(CloudStatus("此安装包未配置云服务，可继续离线使用。"))
        } else {
            authorize(null)
        }
    }

    private fun offline(next: CloudStatus) {
        active?.revoke()
        active = null
        status.value = next
        switch(DemoMode.DEMO_OFFLINE)
    }

    private fun online(invite: InviteClient?) {
        active = CloudSession(invite, invite?.deviceId,
            onReady = { session ->
                scope.launch {
                    if (session === active) status.update {
                        if (it.sessionError == "network_error") it.copy(sessionError = null) else it
                    }
                }
            },
            failure = { session, code -> scope.launch { failure(session, code.lowercase()) } },
        )
        status.value = CloudStatus()
        switch(DemoMode.DEMO_FULL)
    }

    fun activate(code: String) {
        if (status.value.input && !status.value.busy && code.isNotBlank()) authorize(code.trim())
    }

    private fun authorize(code: String?) {
        status.value = CloudStatus("正在检查设备授权…", busy = true)
        scope.launch {
            try {
                val invite = client ?: withContext(Dispatchers.IO) { create() }.also { client = it }
                if (code != null) invite.activate(code)
                if (invite.deviceId == null) {
                    offline(CloudStatus("首次使用云服务，请输入管理员提供的一次性邀请码。", input = true))
                } else online(invite)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                offline(CloudStatus(accessHint((e as? InviteException)?.code), input = true))
            }
        }
    }

    private suspend fun failure(session: CloudSession, code: String) {
        if (session !== active) return
        when (code) {
            "device_revoked", "key_lost", "not_activated" -> {
                offline(CloudStatus("正在清理失效授权…", busy = true))
                try {
                    withContext(Dispatchers.IO) { session.invite?.clear() }
                    status.value = CloudStatus(accessHint(code), input = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    status.value = CloudStatus("清理授权失败，请重启后重试。")
                }
            }
            "quota_exceeded", "access_unavailable", "service_unavailable",
            "too_many_connections", "rate_limited" ->
                offline(CloudStatus(accessHint(code) + " 已切换离线。"))
            "bad_auth", "session_recover_denied",
            "network_error", "invalid_token", "invalid_proof", "key_unavailable",
            "service_error", "redirect_rejected", "invalid_ticket",
            "invalid_response" -> status.update { it.copy(sessionError = code) }
        }
    }

    fun consent(diagnostic: Boolean, audio: Boolean) {
        val session = active ?: return
        session.setConsent(diagnostic, diagnostic && audio)
        status.update { it.copy(diagnostic = diagnostic, audio = diagnostic && audio) }
    }

    fun configure(config: DemoConfig): DemoConfig {
        if (!config.cloud.enabled) return config
        val session = checkNotNull(active)
        return config.copy(cloud = if (session.invite == null) config.cloud.copy(gatewayUrl = selfHosted)
            else config.cloud.copy(
                gatewayUrl = "wss://" + inviteOrigin(origin).removePrefix("https://") + "/ws",
                deviceId = checkNotNull(session.deviceId), authToken = null,
                telemetry = config.cloud.telemetry?.copy(url = null, accessToken = null),
            ))
    }
}

internal class CloudSession(
    val invite: InviteClient?,
    val deviceId: String?,
    private val onReady: (CloudSession) -> Unit,
    private val failure: (CloudSession, String) -> Unit,
) {
    @Volatile var telemetry: TelemetryClient? = null
    @Volatile var diagnostic = false
        private set
    @Volatile var audio = false
        private set
    @Volatile private var retired = false

    fun setConsent(enabled: Boolean, recordings: Boolean) {
        val withdraw = diagnostic && !enabled || audio && !recordings
        diagnostic = enabled
        audio = enabled && recordings
        if (withdraw) telemetry?.revokeConsent()
    }

    fun revoke() {
        retired = true
        setConsent(false, false)
    }

    fun gatewayReady() = onReady(this)

    fun error(code: String) = failure(this, code)

    private suspend fun <T> request(voice: Boolean = false, block: suspend InviteClient.() -> T): T {
        val client = checkNotNull(invite)
        check(!retired && deviceId == client.deviceId)
        return try {
            client.block().also { check(!retired && deviceId == client.deviceId) }
        } catch (e: InviteException) {
            // Optional diagnostics use separate credentials and can fail while voice is connected.
            if (voice || e.code != "network_error") error(e.code)
            throw e
        }
    }

    suspend fun ticket() = request(voice = true) { this.ticket() }
    suspend fun headers(method: String, url: String): UploadHeaders {
        val initial = request { uploadHeaders(method, url) }
        val current = { !retired && deviceId == invite?.deviceId && initial.current() }
        val refresh = initial.refresh ?: return UploadHeaders(initial.values, current, initial.invalidate)
        return UploadHeaders(initial.values, current, initial.invalidate) { permitted ->
            val fresh = request { refresh { current() && permitted() } }
            UploadHeaders(fresh.values, { current() && fresh.current() }, fresh.invalidate)
        }
    }
}

private fun accessHint(code: String?) = when (code) {
    "invite_invalid" -> "邀请码无效、已使用或已过期，请核对或联系管理员。"
    "device_revoked", "key_lost", "not_activated" -> "设备授权已失效，已切换离线。请联系管理员重新邀请。"
    "quota_exceeded" -> "云服务额度已用完，请稍后再试。"
    "too_many_connections" -> "连接数量已达上限，请关闭其他连接后重试。"
    "rate_limited" -> "操作过于频繁，请稍后再试。"
    "session_recover_denied" -> "上次会话已失效，请重新发起对话。"
    "access_unavailable", "service_unavailable" -> "云服务暂时不可用，请稍后重试。"
    "network_error" -> "无法连接云服务，请检查网络后重试。"
    else -> "未能验证云服务授权，请重试或联系管理员。"
}
