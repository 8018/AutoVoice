package com.autovoice.dm

import com.autovoice.business.api.BusinessCommand
import com.autovoice.business.api.AdoptedInputHandler
import com.autovoice.business.api.AdoptedTurn
import com.autovoice.business.api.BusinessHandler
import com.autovoice.business.api.BusinessResult
import com.autovoice.business.api.OperationId
import com.autovoice.tts.api.TtsOutput
import com.autovoice.tts.api.RealtimePlaybackToken
import com.autovoice.voicecore.ActionReply
import com.autovoice.voicecore.AudioStreamEnd
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.NluResult
import com.autovoice.voicecore.Reply
import com.autovoice.voicecore.ProposalReply
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voicecore.TextReply

/**
 * Routes an accepted semantic result to UI, business execution and speech output.
 *
 * Domain branching lives behind [AdoptedInputHandler] and [BusinessHandler]. The continuation
 * carried by [BusinessResult] is the only output-policy hint this dispatcher inspects.
 *
 * The callback forms are the production path: business execution is an asynchronous effect
 * receipt, so a result arriving after its turn was replaced ends as [Outcome.STALE]. The legacy
 * return-value forms remain only for isolated dispatcher tests with a synchronous executor.
 */
class ResponseDispatcher(
    private val output: TtsOutput,
    private val business: BusinessHandler,
    private val onExecution: (String, Intent, BusinessResult) -> Unit = { _, _, _ -> },
    private val onFailure: (String) -> Unit = {},
    private val isCurrentRecord: (String) -> Boolean,
    private val onRecognized: (String?) -> Unit,
    private val onReplyText: (String) -> Unit,
    private val beginDocument: (String) -> Boolean = { false },
    private val onDocumentReply: (String, String, Boolean) -> Unit = { _, text, _ -> onReplyText(text) },
    private val adoptedInput: AdoptedInputHandler? = null,
    private val beginExternalStream: (String) -> Boolean = { false },
    private val speakDelegate: (String, String) -> Unit = { recordId, text -> output.speak(recordId, text) },
    private val playDelegate: (String, AudioReply) -> Unit = { recordId, reply -> output.play(recordId, reply) },
    private val playStreamDelegate: ((String, StreamingAudioReply, (AudioStreamEnd) -> Unit) -> Unit)? = null,
    /** Production async business executor; null keeps the synchronous test-only path. */
    private val deferBusiness: ((BusinessCommand, (BusinessResult) -> Unit) -> Unit)? = null,
    /** Realtime chat has its own scope even while the main dialogue is DORMANT. */
    private val realtimeBusiness: ((BusinessCommand, Long, (BusinessResult) -> Unit) -> Unit)? = null,
) {
    enum class Outcome { OUTPUT_REQUESTED, NO_OUTPUT, STALE }

    private fun dispatchAdopted(turn: AdoptedTurn, onOutcome: (Outcome) -> Unit): Boolean {
        val recordId = turn.turnId
        if (recordId.isBlank() || !isCurrentRecord(recordId)) {
            onOutcome(Outcome.STALE)
            return true
        }
        val input = adoptedInput ?: return false
        val completed = java.util.concurrent.atomic.AtomicBoolean()
        fun deliver(response: String) {
            if (!completed.compareAndSet(false, true)) return
            when {
                !isCurrentRecord(recordId) -> onOutcome(Outcome.STALE)
                response.isBlank() -> onOutcome(Outcome.NO_OUTPUT)
                else -> {
                    input.reply(recordId, response)
                    onReplyText(response)
                    speakDelegate(recordId, response)
                    onOutcome(Outcome.OUTPUT_REQUESTED)
                }
            }
        }
        var deferred = false
        val response = input.adopt(turn.copy(deferReply = {
            deferred = true
            ::deliver
        }))
        if (deferred) return true
        if (response == null) return false
        deliver(response)
        return true
    }

    fun dispatchCloud(recordId: String, reply: Reply): Outcome {
        check(deferBusiness == null) { "async business executor requires dispatchCloud(recordId, reply, onOutcome)" }
        var outcome: Outcome? = null
        dispatchCloud(recordId, reply) { outcome = it }
        return outcome ?: Outcome.NO_OUTPUT
    }

    fun dispatchCloud(recordId: String, reply: Reply, onOutcome: (Outcome) -> Unit) {
        if (!isCurrentRecord(recordId)) {
            onOutcome(Outcome.STALE)
            return
        }
        if (reply.asrText.isNotBlank()) onRecognized(reply.asrText)
        val intent = (reply as? ActionReply)?.intent ?: (reply as? AudioReply)?.intent
        // The negotiated flow already holds the submitted text or the final ASR event.
        // A model's echoed asrText is not permission to select, confirm or stop.
        if (dispatchAdopted(AdoptedTurn(recordId, "", intent, (reply as? ProposalReply)?.frame), onOutcome)) return
        when (reply) {
            is ProposalReply -> onOutcome(Outcome.NO_OUTPUT)
            is AudioReply -> {
                val handle: (BusinessResult) -> Unit = { result ->
                    if (!isCurrentRecord(recordId) && !result.sessionBoundary) onOutcome(Outcome.STALE)
                    else when (result.status) {
                        BusinessResult.Status.APPLIED -> {
                            val continuation = continuationOutcome(recordId, result)
                            if (continuation != null) onOutcome(continuation)
                            else {
                                if (reply.speakText.isNotBlank()) onReplyText(reply.speakText)
                                adoptedInput?.reply(recordId, reply.speakText)
                                playDelegate(recordId, reply)
                                onOutcome(Outcome.OUTPUT_REQUESTED)
                            }
                        }
                        BusinessResult.Status.FAILED -> {
                            reportExecutionFailure(recordId)
                            onOutcome(Outcome.OUTPUT_REQUESTED)
                        }
                        else -> onOutcome(Outcome.NO_OUTPUT)
                    }
                }
                val replyIntent = reply.intent
                if (replyIntent == null) handle(BusinessResult.applied())
                else execute(recordId, replyIntent, handle)
            }
            is StreamingAudioReply -> {
                val onComplete: (AudioStreamEnd) -> Unit = { end ->
                    if (isCurrentRecord(recordId)) {
                        val deliver: (BusinessResult?) -> Unit = { result ->
                            if ((isCurrentRecord(recordId) || result?.sessionBoundary == true) &&
                                (result == null || result.status == BusinessResult.Status.APPLIED)
                            ) {
                                adoptedInput?.reply(recordId, end.speakText)
                                if (end.speakText.isNotBlank()) onReplyText(end.speakText)
                                if (end.asrText.isNotBlank()) onRecognized(end.asrText)
                            }
                        }
                        val endIntent = end.intent
                        if (endIntent == null) deliver(null)
                        else execute(recordId, endIntent) { deliver(it) }
                    }
                }
                if (playStreamDelegate != null) playStreamDelegate(recordId, reply, onComplete)
                else output.playStream(recordId, reply, onComplete)
                onOutcome(Outcome.OUTPUT_REQUESTED)
            }
            is TextReply -> {
                if (reply.text.isNotBlank()) onDocumentReply(recordId, reply.text, true)
                if (reply.text.isBlank()) onOutcome(Outcome.NO_OUTPUT)
                else {
                    adoptedInput?.reply(recordId, reply.speakText)
                    speakDelegate(recordId, reply.speakText)
                    onOutcome(Outcome.OUTPUT_REQUESTED)
                }
            }
            is ActionReply -> execute(recordId, reply.intent) { result ->
                if (!isCurrentRecord(recordId) && !result.sessionBoundary) onOutcome(Outcome.STALE)
                else when (result.status) {
                    BusinessResult.Status.APPLIED -> {
                        val continuation = continuationOutcome(recordId, result)
                        if (continuation != null) onOutcome(continuation)
                        else {
                            // Only the device knows the actual post-operation state. Every adapter uses
                            // the same rule: a non-blank execution text overrides the cloud wording.
                            val spoken = result.speakText?.takeIf(String::isNotBlank) ?: reply.speakText
                            if (spoken.isNotBlank()) onReplyText(spoken)
                            if (spoken.isBlank()) onOutcome(Outcome.NO_OUTPUT)
                            else {
                                adoptedInput?.reply(recordId, spoken)
                                speakDelegate(recordId, spoken)
                                onOutcome(Outcome.OUTPUT_REQUESTED)
                            }
                        }
                    }
                    BusinessResult.Status.FAILED -> {
                        reportExecutionFailure(recordId)
                        onOutcome(Outcome.OUTPUT_REQUESTED)
                    }
                    else -> onOutcome(Outcome.NO_OUTPUT)
                }
            }
        }
    }

    fun dispatchLocal(recordId: String, nlu: NluResult): Outcome {
        check(deferBusiness == null) { "async business executor requires dispatchLocal(recordId, nlu, onOutcome)" }
        var outcome: Outcome? = null
        dispatchLocal(recordId, nlu) { outcome = it }
        return outcome ?: Outcome.NO_OUTPUT
    }

    fun dispatchLocal(recordId: String, nlu: NluResult, onOutcome: (Outcome) -> Unit) {
        if (!isCurrentRecord(recordId)) {
            onOutcome(Outcome.STALE)
            return
        }
        nlu.recognizedText?.takeIf(String::isNotBlank)?.let(onRecognized)
        val turn = AdoptedTurn(recordId, nlu.recognizedText.orEmpty(), nlu.intent, cloud = false)
        if (dispatchAdopted(turn, onOutcome)) return
        if (nlu.intent.isUnknown()) {
            onReplyText(LOCAL_UNKNOWN_PHRASE)
            adoptedInput?.reply(recordId, LOCAL_UNKNOWN_PHRASE)
            speakDelegate(recordId, LOCAL_UNKNOWN_PHRASE)
            onOutcome(Outcome.OUTPUT_REQUESTED)
            return
        }
        execute(recordId, nlu.intent) { result ->
            if (!isCurrentRecord(recordId) && !result.sessionBoundary) onOutcome(Outcome.STALE)
            else if (result.status == BusinessResult.Status.APPLIED &&
                result.continuation == BusinessResult.Continuation.STREAM_DOCUMENT
            ) {
                onOutcome(if (beginDocument(recordId)) Outcome.OUTPUT_REQUESTED else Outcome.NO_OUTPUT)
            } else {
                val applied = result.speakText?.takeIf {
                    result.status == BusinessResult.Status.APPLIED && it.isNotBlank()
                }
                if (applied == null) onOutcome(Outcome.NO_OUTPUT)
                else {
                    adoptedInput?.reply(recordId, applied)
                    speakDelegate(recordId, applied)
                    onOutcome(Outcome.OUTPUT_REQUESTED)
                }
            }
        }
    }

    fun dispatchFailure(recordId: String) {
        onFailure(recordId)
        speakDelegate(recordId, FALLBACK_PHRASE)
    }

    internal fun completeRealtime(token: RealtimePlaybackToken, end: AudioStreamEnd) {
        if (end.speakText.isNotBlank()) onReplyText(end.speakText)
        end.intent?.takeIf {
            OperationId.from(it) == OperationId.CONVERSATION_EXIT_CHAT
        }?.let { intent ->
            val command = BusinessCommand(token.playbackOwner, intent)
            if (realtimeBusiness != null) realtimeBusiness(command, token.generation) { }
            else business.handle(command)
        }
    }

    private fun continuationOutcome(recordId: String, result: BusinessResult): Outcome? =
        when (result.continuation) {
            BusinessResult.Continuation.STREAM_DOCUMENT ->
                if (beginDocument(recordId)) Outcome.OUTPUT_REQUESTED else Outcome.NO_OUTPUT
            BusinessResult.Continuation.EXTERNAL_STREAM -> {
                beginExternalStream(recordId)
                null
            }
            BusinessResult.Continuation.SPEAK -> null
        }

    private fun execute(recordId: String, intent: Intent, onResult: (BusinessResult) -> Unit) {
        if (recordId.isBlank() || !isCurrentRecord(recordId)) {
            onResult(BusinessResult.rejected())
            return
        }
        val command = BusinessCommand(recordId, intent)
        val complete: (BusinessResult) -> Unit = { result ->
            if (isCurrentRecord(recordId) || result.sessionBoundary) onExecution(recordId, intent, result)
            onResult(result)
        }
        val deferred = deferBusiness
        if (deferred != null) deferred(command, complete)
        else complete(business.handle(command))
    }

    private fun reportExecutionFailure(recordId: String) {
        if (!isCurrentRecord(recordId)) return
        onReplyText(EXECUTION_FAILED_PHRASE)
        speakDelegate(recordId, EXECUTION_FAILED_PHRASE)
    }

    companion object {
        private const val FALLBACK_PHRASE = "网络开小差了，请稍后再试"
        private const val EXECUTION_FAILED_PHRASE = "这个操作没有执行，请再说一次"
        const val LOCAL_UNKNOWN_PHRASE = "抱歉，本地暂不支持这个指令，请联网后再试"
    }
}
