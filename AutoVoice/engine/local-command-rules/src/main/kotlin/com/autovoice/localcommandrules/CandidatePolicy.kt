package com.autovoice.localcommandrules

import com.autovoice.safety.ContentRules
import com.autovoice.voicecore.DeviceCandidate
import com.autovoice.voicecore.DeviceCommand
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.NluResult

object CandidatePolicy {
    /** Other local engines retain their original result and waiting policy. */
    fun normalize(intent: Intent): Intent {
        if (!intent.isUnknown() && !DeviceCommand.NAVIGATION_STOP_NAVIGATION.matches(intent) &&
            intent.domain != "window" && intent.domain != "conversation") return intent
        return when (val result = DeviceCandidate.classify(intent)) {
            is DeviceCandidate.Action -> result.intent
            is DeviceCandidate.Error -> Intent.unknown(intent.domain)
            DeviceCandidate.Miss -> intent
        }
    }

    fun normalize(nlu: NluResult): NluResult {
        val intent = normalize(nlu.intent)
        val text = if (intent.isImmediateLocalCommand()) {
            nlu.recognizedText?.takeIf { ContentRules.classify(it) == null }
        } else nlu.recognizedText
        return nlu.copy(intent = intent, recognizedText = text)
    }

    // The SDK can truncate “退出导航” to “退出”. Let the full cloud transcript resolve it.
    fun isImmediate(nlu: NluResult): Boolean = nlu.intent.isImmediateLocalCommand() &&
        !(DeviceCommand.CONVERSATION_EXIT_DIALOGUE.matches(nlu.intent) && nlu.recognizedText?.trim() == "退出")

    fun evidence(text: String?) = Evidence(
        text?.let(LocalCommandRules::strict)?.takeUnless(Intent::isUnknown),
        LocalCommandRules.excludedDomains(text),
    )

    /** Immutable evidence stays bound to the capture even if a new turn starts before EOF. */
    class Evidence internal constructor(private val command: Intent?, private val excluded: Set<String>) {
        fun accept(text: String?, intent: Intent?): Evidence? {
            val next = evidence(text)
            val veto = excluded + next.excluded
            if (intent?.domain in veto || conflicts(command, next.command) ||
                conflicts(command, intent) || conflicts(next.command, intent)) return null
            return Evidence(command ?: next.command, veto)
        }
    }

    /** Only compare slots that both canonical intents supply. Missing data cannot establish a conflict. */
    fun conflicts(evidence: Intent?, other: Intent?): Boolean {
        if (evidence == null || other == null) return false
        if (evidence.domain != other.domain || evidence.intent != other.intent) return true
        return evidence.slots.any { (key, value) ->
            val candidate = other.slots[key] ?: return@any false
            value.type != candidate.type || value.value != candidate.value ||
                (value.unit != null && candidate.unit != null && value.unit != candidate.unit)
        }
    }
}
