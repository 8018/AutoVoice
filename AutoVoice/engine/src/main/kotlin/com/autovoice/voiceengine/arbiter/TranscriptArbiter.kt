package com.autovoice.voiceengine.arbiter

import com.autovoice.localcommandrules.LocalCommandRules
import com.autovoice.voicecore.ActionReply
import com.autovoice.voicecore.AsrResult
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voiceengine.api.EngineResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import com.autovoice.voiceengine.api.AsrEvent
import com.autovoice.voiceengine.api.MONO_INPUT_ZONE
import com.autovoice.voiceengine.api.RecognitionSource

/** One partial stream per capture. A local final may be refined once by the cloud before semantics wins. */
internal class TranscriptArbiter(submittedText: String? = null) {
    private var turnId: String? = null
    var zone = MONO_INPUT_ZONE
        private set
    private var permit: (() -> Boolean)? = null
    private var partialSource: RecognitionSource? = null
    private var finalCommand: Intent? = command(submittedText)
    private var excludedDomains = LocalCommandRules.excludedDomains(submittedText)
    private var localFinal = false
    private var lastPartial: String? = null

    @Synchronized
    fun begin(id: String, doa: Int = MONO_INPUT_ZONE, valid: (() -> Boolean)? = null) {
        finalCommand = null
        excludedDomains = emptySet()
        turnId = id
        zone = doa
        permit = valid
        localFinal = false
        partialSource = null
        lastPartial = null
    }

    /** The accepted endpoint owns its captured audio even after its zone closes to new input. */
    @Synchronized
    fun finalizeInput(id: String) {
        if (turnId == id) permit = null
    }

    @Synchronized
    fun submit(id: String, source: RecognitionSource, result: AsrResult, publish: (AsrEvent) -> Unit): Boolean {
        if (turnId != id || result.text.isBlank() || permit?.invoke() == false) return false
        if (result.isFinal) {
            when (source) {
                RecognitionSource.CLOUD -> clear()
                RecognitionSource.LOCAL -> {
                    if (localFinal) return false
                    localFinal = true
                }
            }
            finalCommand = command(result.text)
            excludedDomains = LocalCommandRules.excludedDomains(result.text)
        } else {
            if (localFinal) return false
            if (partialSource != null && partialSource != source || lastPartial == result.text) return false
            partialSource = source
            lastPartial = result.text
        }
        publish(AsrEvent(id, zone, source, result.text, result.isFinal))
        return true
    }

    /** Called on the FIFO consumer immediately before committing the winner. A rejected command
     * leaves the turn open for the other route. Capture replacement never changes this evidence. */
    @Synchronized
    fun select(candidate: EngineResult, scope: CoroutineScope): EngineResult? {
        val expected = finalCommand
        val intent = when (candidate) {
            is EngineResult.Local -> candidate.nlu.intent
            is EngineResult.Cloud -> when (val reply = candidate.reply) {
                is ActionReply -> reply.intent
                is AudioReply -> reply.intent
                else -> null
            }
        }
        val text = when (candidate) {
            is EngineResult.Local -> candidate.nlu.recognizedText
            is EngineResult.Cloud -> candidate.reply.asrText
        }
        val embedded = command(text)
        val excluded = excludedDomains + LocalCommandRules.excludedDomains(text)
        if (intent?.domain in excluded) return null
        if (conflicts(expected, embedded) || conflicts(expected, intent) || conflicts(embedded, intent)) return null
        clear()
        val stream = (candidate as? EngineResult.Cloud)?.reply as? StreamingAudioReply ?: return candidate
        // Streaming actions arrive at EOF, after the semantic winner has already been emitted.
        val completion = scope.async {
            val end = stream.completion.await()
            val endCommand = command(end.asrText)
            val evidence = expected ?: embedded
            val domain = end.intent?.domain
            if (domain in excluded || domain in LocalCommandRules.excludedDomains(end.asrText) ||
                conflicts(evidence, endCommand) || conflicts(evidence, end.intent) || conflicts(endCommand, end.intent))
                end.copy(intent = null, asrText = "", speakText = "")
            else end
        }
        return EngineResult.Cloud(stream.copy(completion = completion))
    }

    private fun command(text: String?): Intent? =
        text?.let(LocalCommandRules::strict)?.takeUnless(Intent::isUnknown)


    @Synchronized
    fun finish(id: String) {
        if (turnId == id) clear()
    }

    @Synchronized
    fun clear() {
        turnId = null
        permit = null
        localFinal = false
        partialSource = null
        lastPartial = null
    }
}

/** Only compare slots that both canonical intents supply. Missing data cannot establish a conflict. */
internal fun conflicts(evidence: Intent?, other: Intent?): Boolean {
    if (evidence == null || other == null) return false
    if (evidence.domain != other.domain || evidence.intent != other.intent) return true
    return evidence.slots.any { (key, value) ->
        val candidate = other.slots[key] ?: return@any false
        value.type != candidate.type || value.value != candidate.value ||
            (value.unit != null && candidate.unit != null && value.unit != candidate.unit)
    }
}
