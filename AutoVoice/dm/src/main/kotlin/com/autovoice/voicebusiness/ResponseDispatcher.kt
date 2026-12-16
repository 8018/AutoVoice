package com.autovoice.voicebusiness

import com.autovoice.business.BusinessCommand
import com.autovoice.business.AdoptedInputHandler
import com.autovoice.business.AdoptedTurn
import com.autovoice.business.BusinessHandler
import com.autovoice.business.BusinessResult
import com.autovoice.tts.TtsOutput
import com.autovoice.tts.RealtimePlaybackToken
import com.autovoice.voicecore.ActionReply
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.NluResult
import com.autovoice.voicecore.Reply
import com.autovoice.voicecore.ProposalReply
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voicecore.TextReply

/** Routes an accepted semantic result to UI, business execution and speech output. */
class ResponseDispatcher(
    private val output: TtsOutput,
    private val business: BusinessHandler,
    private val onExecution: (String, Intent, BusinessResult) -> Unit = { _, _, _ -> },
    private val onFailure: (String) -> Unit = {},
    private val isCurrentTurn: (String) -> Boolean,
    private val onRecognized: (String?) -> Unit,
    private val onReplyText: (String) -> Unit,
    private val beginNews: (String) -> Boolean = { false },
    private val onDocumentReply: (String, String, Boolean) -> Unit = { _, text, _ -> onReplyText(text) },
    private val adoptedInput: AdoptedInputHandler? = null,
) {
    enum class Outcome { OUTPUT_REQUESTED, NO_OUTPUT, STALE }

    private fun dispatchNavigation(turn: AdoptedTurn): Outcome? {
        val turnId = turn.turnId
        if (turnId.isBlank() || !isCurrentTurn(turnId)) return Outcome.STALE
        val response = adoptedInput?.adopt(turn) ?: return null
        if (response.isBlank()) return Outcome.NO_OUTPUT
        adoptedInput?.reply(turnId, response)
        onReplyText(response)
        output.speak(turnId, response)
        return Outcome.OUTPUT_REQUESTED
    }

    fun dispatchCloud(turnId: String, reply: Reply): Outcome {
        if (!isCurrentTurn(turnId)) return Outcome.STALE
        if (reply.asrText.isNotBlank()) onRecognized(reply.asrText)
        val intent = (reply as? ActionReply)?.intent ?: (reply as? AudioReply)?.intent
        // The negotiated flow already holds the submitted text or the final ASR event.
        // A model's echoed asrText is not permission to select, confirm or stop.
        dispatchNavigation(AdoptedTurn(turnId, "", intent, (reply as? ProposalReply)?.frame))
            ?.let { return it }
        return when (reply) {
            is ProposalReply -> Outcome.NO_OUTPUT
            is AudioReply -> {
                val result = reply.intent?.let { execute(turnId, it) }
                    ?: BusinessResult.applied()
                if (result.status == BusinessResult.Status.APPLIED) {
                    if (reply.speakText.isNotBlank()) onReplyText(reply.speakText)
                    adoptedInput?.reply(turnId, reply.speakText)
                    output.play(turnId, reply)
                    Outcome.OUTPUT_REQUESTED
                } else if (result.status == BusinessResult.Status.FAILED) {
                    reportExecutionFailure(turnId)
                    Outcome.OUTPUT_REQUESTED
                } else Outcome.NO_OUTPUT
            }
            is StreamingAudioReply -> {
                output.playStream(turnId, reply) { end ->
                    if (!isCurrentTurn(turnId)) return@playStream
                    val result = end.intent?.let { execute(turnId, it) }
                    if (!isCurrentTurn(turnId)) return@playStream
                    if (result != null && result.status != BusinessResult.Status.APPLIED) return@playStream
                    adoptedInput?.reply(turnId, end.speakText)
                    if (end.speakText.isNotBlank()) onReplyText(end.speakText)
                    if (end.asrText.isNotBlank()) onRecognized(end.asrText)
                }
                Outcome.OUTPUT_REQUESTED
            }
            is TextReply -> {
                if (reply.text.isNotBlank()) onDocumentReply(turnId, reply.text, true)
                if (reply.text.isBlank()) Outcome.NO_OUTPUT else {
                    adoptedInput?.reply(turnId, reply.speakText)
                    output.speak(turnId, reply.speakText)
                    Outcome.OUTPUT_REQUESTED
                }
            }
            is ActionReply -> {
                val result = execute(turnId, reply.intent)
                when (result.status) {
                    BusinessResult.Status.APPLIED -> {
                        if (reply.intent.domain == "news" && reply.intent.intent == "read_briefing") {
                            return if (beginNews(turnId)) Outcome.OUTPUT_REQUESTED else Outcome.NO_OUTPUT
                        }
                        // Only the device knows the actual post-operation state.
                        val spoken = if (reply.intent.domain == "climate" && reply.intent.intent == "apply")
                            result.speakText ?: reply.speakText else reply.speakText
                        if (spoken.isNotBlank()) onReplyText(spoken)
                        if (spoken.isBlank()) Outcome.NO_OUTPUT else {
                            adoptedInput?.reply(turnId, spoken)
                            output.speak(turnId, spoken)
                            Outcome.OUTPUT_REQUESTED
                        }
                    }
                    BusinessResult.Status.FAILED -> {
                        reportExecutionFailure(turnId)
                        Outcome.OUTPUT_REQUESTED
                    }
                    else -> Outcome.NO_OUTPUT
                }
            }
        }
    }

    fun dispatchLocal(turnId: String, nlu: NluResult): Outcome {
        nlu.recognizedText?.takeIf(String::isNotBlank)?.let(onRecognized)
        dispatchNavigation(AdoptedTurn(turnId, nlu.recognizedText.orEmpty(), nlu.intent, cloud = false))
            ?.let { return it }
        val result = execute(turnId, nlu.intent)
        val applied = result.speakText?.takeIf { result.status == BusinessResult.Status.APPLIED && it.isNotBlank() }
            ?: return Outcome.NO_OUTPUT
        adoptedInput?.reply(turnId, applied)
        output.speak(turnId, applied)
        return Outcome.OUTPUT_REQUESTED
    }

    fun dispatchFailure(turnId: String) {
        onFailure(turnId)
        output.speak(turnId, FALLBACK_PHRASE)
    }

    fun dispatchRealtime(token: RealtimePlaybackToken, reply: StreamingAudioReply) {
        output.playRealtimeStream(token, reply) { end ->
            if (end.speakText.isNotBlank()) onReplyText(end.speakText)
            end.intent?.takeIf { it.domain == "conversation" }?.let {
                business.handle(BusinessCommand(token.playbackOwner, it))
            }
        }
    }

    private fun execute(
        turnId: String,
        intent: Intent,
    ): BusinessResult {
        if (turnId.isBlank() || !isCurrentTurn(turnId) || intent.domain == "navigation") {
            return BusinessResult.rejected()
        }
        val result = business.handle(BusinessCommand(turnId, intent))
        recordExecution(turnId, intent, result)
        return result
    }

    private fun reportExecutionFailure(turnId: String) {
        if (!isCurrentTurn(turnId)) return
        onReplyText(EXECUTION_FAILED_PHRASE)
        output.speak(turnId, EXECUTION_FAILED_PHRASE)
    }

    private fun recordExecution(
        turnId: String,
        intent: Intent,
        result: BusinessResult,
    ) {
        onExecution(turnId, intent, result)
    }

    companion object {
        private const val FALLBACK_PHRASE = "网络开小差了，请稍后再试"
        private const val EXECUTION_FAILED_PHRASE = "这个操作没有执行，请再说一次"
    }
}
