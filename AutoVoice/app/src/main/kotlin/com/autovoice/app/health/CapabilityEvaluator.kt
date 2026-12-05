package com.autovoice.app.health

import com.autovoice.voicecore.health.*
import com.autovoice.voiceengine.health.EngineCapabilityEvaluator

data class CapabilitySummary(val features: Map<String, CapabilityAvailability> = emptyMap(), val summary: String = "",
    val canTriggerManual: Boolean = true, val configUsable: Boolean = false, val canSubmitText: Boolean = false)
internal object CapabilityEvaluator {
    fun evaluate(snapshot: ComponentHealthSnapshot, online: Boolean, auxiliaryBridgeAvailable: Boolean = true, localBridgeAvailable: Boolean = true, cloudRouteEnabled: Boolean = online, capturePathUnavailable: Boolean = false, openMicDeviceValidated: Boolean = true): CapabilitySummary {
        val components = snapshot.components
        val result = EngineCapabilityEvaluator.evaluate(snapshot, online, auxiliaryBridgeAvailable,
            localBridgeAvailable, cloudRouteEnabled, capturePathUnavailable, openMicDeviceValidated)
        val failures = listOf("capture" to "麦克风", "local.asr" to "本地识别", "frontend" to "音频处理", "vad" to "语音分段", "wake" to "语音唤醒", "playback" to "语音播放")
            .filter { it.first in result.failedComponents }.map { it.second }.distinct()
        val summary = when {
            "config" in result.failedComponents -> "配置暂不可用，请查看组件状态"
            components["capture"]?.error?.code == ErrorCode.MIC_PERMISSION_DENIED -> "需要录音权限，请允许麦克风访问"
            capturePathUnavailable -> "语音处理暂不可用，请查看组件状态"
            failures.isNotEmpty() -> "语音功能受限：${failures.joinToString("、")}暂不可用"
            components.values.any { it.lifecycle == Lifecycle.INITIALIZING } -> "语音组件准备中"
            !localBridgeAvailable -> "本地语音尚未就绪"
            else -> ""
        }
        return CapabilitySummary(result.features, summary, result.canTriggerManual, result.configUsable, result.canSubmitText)
    }
}
