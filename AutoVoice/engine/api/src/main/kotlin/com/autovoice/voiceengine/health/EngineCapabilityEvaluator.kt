package com.autovoice.voiceengine.health

import com.autovoice.voicecore.health.*

data class EngineCapabilities(
    val features: Map<String, CapabilityAvailability>,
    val failedComponents: Set<String>,
    val canTriggerManual: Boolean,
    val configUsable: Boolean,
    val canSubmitText: Boolean,
)

object EngineCapabilityEvaluator {
    fun evaluate(
        snapshot: ComponentHealthSnapshot,
        online: Boolean,
        auxiliaryBridgeAvailable: Boolean = true,
        localBridgeAvailable: Boolean = true,
        cloudRouteEnabled: Boolean = online,
        capturePathUnavailable: Boolean = false,
        openMicDeviceValidated: Boolean = true,
    ): EngineCapabilities {
        val components = snapshot.components
        val terminal = setOf(Lifecycle.FAILED, Lifecycle.RELEASED)
        fun failed(id: String): Boolean {
            val component = components[id] ?: return false
            if (component.lifecycle != Lifecycle.BLOCKED) {
                return component.lifecycle in terminal || component.health == Health.UNAVAILABLE
            }
            val cause = components[component.rootCauseId] ?: return false
            return cause.lifecycle in terminal || cause.health == Health.UNAVAILABLE
        }

        fun availability(vararg ids: String): CapabilityAvailability {
            val values = ids.mapNotNull(components::get)
            return when {
                ids.any(::failed) -> CapabilityAvailability.UNAVAILABLE
                values.any { it.lifecycle == Lifecycle.DISABLED } -> CapabilityAvailability.DISABLED
                values.size < ids.size || values.any { it.lifecycle != Lifecycle.READY } -> CapabilityAvailability.PENDING
                values.any { it.health == Health.DEGRADED } -> CapabilityAvailability.LIMITED
                else -> CapabilityAvailability.AVAILABLE
            }
        }

        val cloudEnabled = online && cloudRouteEnabled
        val auxiliaryAvailable = auxiliaryBridgeAvailable && !capturePathUnavailable
        val features = mapOf(
            "wake" to availability("wake"),
            "local" to if (localBridgeAvailable && !capturePathUnavailable) availability("frontend", "local.asr", "local.nlu")
                else CapabilityAvailability.UNAVAILABLE,
            "cloud" to when {
                !cloudEnabled -> CapabilityAvailability.DISABLED
                capturePathUnavailable -> CapabilityAvailability.UNAVAILABLE
                else -> availability("frontend", "vad", "cloud")
            },
            "playback" to availability("playback"),
            "barge_in" to if (auxiliaryAvailable && openMicDeviceValidated) availability("frontend", "aec", "vad.aux")
                else CapabilityAvailability.UNAVAILABLE,
            "follow_up" to if (auxiliaryAvailable) availability("frontend", "vad.aux") else CapabilityAvailability.UNAVAILABLE,
            "text" to if (cloudEnabled) availability("config", "cloud") else CapabilityAvailability.DISABLED,
        )
        val configReady = components["config"]?.lifecycle == Lifecycle.READY
        return EngineCapabilities(
            features = features,
            failedComponents = components.keys.filterTo(mutableSetOf(), ::failed),
            canTriggerManual = !failed("config") && !failed("frontend") && !capturePathUnavailable,
            configUsable = configReady,
            canSubmitText = cloudEnabled && configReady,
        )
    }
}
