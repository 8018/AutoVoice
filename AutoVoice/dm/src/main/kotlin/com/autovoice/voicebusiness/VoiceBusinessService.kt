package com.autovoice.voicebusiness

import com.autovoice.business.BusinessHandler
import com.autovoice.business.AdoptedInputHandler
import com.autovoice.business.BusinessResult
import com.autovoice.tts.PlaybackInterruptionReason
import com.autovoice.tts.PlaybackStage
import com.autovoice.tts.RealtimePlaybackToken
import com.autovoice.tts.TtsOutput
import com.autovoice.voicebusiness.dialog.AdmissionEvidence
import com.autovoice.voicebusiness.dialog.ConversationController
import com.autovoice.voicebusiness.dialog.DialogueSnapshot
import com.autovoice.voicebusiness.dialog.DialogueState
import com.autovoice.voicebusiness.dialog.microphoneRoute
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voiceengine.api.EngineResult
import com.autovoice.voiceengine.api.CaptureEvent
import com.autovoice.voiceengine.api.AsrEvent
import com.autovoice.voiceengine.api.WakeEvent
import com.autovoice.voiceengine.api.EngineEvents
import com.autovoice.voiceengine.api.RecognitionSource
import com.autovoice.voiceengine.api.EngineDialoguePort
import com.autovoice.voiceengine.api.MONO_INPUT_ZONE
import com.autovoice.voiceengine.api.ALL_INPUT_ZONES
import com.autovoice.voiceengine.api.TextSubmission
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Business-side owner of dialogue, semantic adoption, response routing and playback policy.
 * ASR, NLU and arbitration may complete late; only this owner decides whether their output is
 * still usable in the active interaction. It does not own capture or candidate production.
 */
class VoiceBusinessService(
    tts: TtsOutput,
    business: BusinessHandler,
    private val scope: CoroutineScope,
    private val dialogueIdleTimeoutMs: Long = 10_000,
    private val engine: EngineDialoguePort,
    private val onTurnAdmitted: (String) -> Unit = {},
    private val onExecution: (String, Intent, BusinessResult) -> Unit = { _, _, _ -> },
    private val onExecutionFailure: (String) -> Unit = {},
    private val onRecognizedText: (String?) -> Unit = {},
    private val onReplyText: (String) -> Unit = {},
    private val news: com.autovoice.business.NewsOutput? = null,
    private val onDocumentReply: (String, String, Boolean) -> Unit = { _, text, _ -> onReplyText(text) },
    private val onCloudPending: (Boolean) -> Unit = {},
    private val onDialogueState: (DialogueSnapshot) -> Unit = {},
    private val finishOpenRounds: (String) -> Unit = {},
    private val endRound: (String, String?) -> Unit = { _, _ -> },
    private val onDialogueIdleTimeout: (DialogueSnapshot) -> Unit = {},
    private val onCurrentTextFailure: () -> Unit = {},
    private val adoptedInput: AdoptedInputHandler? = null,
) : EngineEvents {
    private val output = tts
    // The listen window can expire while a displayed task is still answerable.
    @Volatile private var lastInputZone: Int? = null
    private var dialogueIdleJob: Job? = null
    private var lastDialogueSnapshot = DialogueSnapshot()
    private var lastFollowUpCapture: String? = null
    val conversation = ConversationController(
        onState = ::onConversationState,
        onTurnAdmitted = { admitted ->
            output.stop(PlaybackInterruptionReason.NEW_TURN)
            engine.confirmTurn(admitted.turnId)
            onTurnAdmitted(admitted.turnId)
        },
        onPendingVisible = onCloudPending,
    )

    private val responses = ResponseDispatcher(
        output = output,
        business = business,
        onExecution = onExecution,
        onFailure = onExecutionFailure,
        isCurrentTurn = ::isCurrentTurn,
        onRecognized = onRecognizedText,
        adoptedInput = adoptedInput,
        onReplyText = onReplyText,
        onDocumentReply = onDocumentReply,
        beginNews = ::beginNews,
    )

    @Synchronized
    override fun onWake(event: WakeEvent) {
        finishOpenRounds("new_interaction")
        val previous = lastInputZone
        if (previous != null && previous != event.doa) adoptedInput?.endInteraction()
        else if (event.keyword.isNotBlank() || conversation.snapshot.value.state == DialogueState.DORMANT)
            adoptedInput?.resetMemory()
        lastInputZone = event.doa
        engine.restartRecognitionForWake(event.doa)
        conversation.onWake(event.doa)
    }

    /** Business admission owns the turn; the engine port only produces its cloud candidate. */
    fun submitText(rawText: String, onAccepted: (String) -> Unit = {}): TextSubmission {
        val text = rawText.trim()
        if (text.isEmpty() || text.length > MAX_TEXT_LENGTH) return TextSubmission.BUSY
        val requestId = UUID.randomUUID().toString()
        if (conversation.snapshot.value.state == DialogueState.DORMANT) adoptedInput?.resetMemory()
        adoptedInput?.capture(requestId, text)
        val reservation = engine.reserveText(requestId, text)
        if (reservation != TextSubmission.ACCEPTED) return reservation
        var committed = false
        try {
            val zone = lastInputZone
            val admitted = conversation.beginExplicitText(requestId, zone) {
                finishOpenRounds("new_explicit_text")
                engine.startRecognition(zone ?: MONO_INPUT_ZONE)
            }
            if (!admitted) return TextSubmission.BUSY
            onAccepted(requestId)
            onRecognizedText(text)
            committed = engine.commitText(requestId)
            return if (committed) TextSubmission.ACCEPTED else TextSubmission.BUSY
        } finally {
            if (!committed) {
                engine.cancelText(requestId)
                if (conversation.isCurrentTurn(requestId)) conversation.onThinkingExpired(requestId)
            }
        }
    }

    override fun onTextFailure(turnId: String): Boolean {
        if (!conversation.isCurrentTurn(turnId)) return false
        conversation.onThinkingExpired(turnId)
        endRound(turnId, "text_request_failed")
        onCurrentTextFailure()
        return true
    }

    override fun onCapture(event: CaptureEvent) {
        val id = event.capture.recordId
        when (event) {
            is CaptureEvent.Started -> {
                val zone = event.capture.doa
                val current = conversation.snapshot.value
                if (current.state != DialogueState.DORMANT && current.doa != zone) {
                    if (lastInputZone != null && lastInputZone != zone) {
                        adoptedInput?.endInteraction()
                        finishOpenRounds("input_zone_changed")
                    }
                    lastInputZone = zone
                    conversation.onWake(zone)
                }
                adoptedInput?.capture(id)
                conversation.beginCapture(id)
                if (event.interruptPlayback) output.stop(PlaybackInterruptionReason.NEW_TURN)
            }
            is CaptureEvent.Opened -> conversation.openCapture(id)
            is CaptureEvent.Finalized -> conversation.onInputFinalized(id)
            is CaptureEvent.Cancelled -> conversation.rejectCapture(id)
        }
    }

    override fun setCloudPending(turnId: String, pending: Boolean) {
        conversation.setPending(turnId, pending)
    }

    override fun onRecognized(event: AsrEvent) {
        if (event.text.isBlank()) return
        if (event.isFinal && event.source == RecognitionSource.CLOUD && !event.realtime) {
            adoptedInput?.transcript(event.recordId, event.text)
        }
        conversation.publishTranscript(event.recordId, event.realtime) { onRecognizedText(event.text) }
    }

    override fun onReplyCaption(turnId: String, text: String) {
        if (text.isNotBlank()) conversation.publishReplyCaption(turnId) { onReplyText(text) }
    }

    override fun onAsrTurnEstablished(turnId: String, source: RecognitionSource) {
        val evidence = when (source) {
            RecognitionSource.LOCAL -> AdmissionEvidence.LOCAL_ASR
            RecognitionSource.CLOUD -> AdmissionEvidence.CLOUD_ASR
        }
        if (turnId.isNotBlank()) conversation.confirmTurn(turnId, evidence)
    }

    override fun onTurnUnrecognized(turnId: String): Boolean {
        if (!conversation.isCurrentTurn(turnId)) return false
        conversation.onThinkingExpired(turnId)
        endRound(turnId, "unrecognized_command")
        return true
    }

    override fun onTurnResult(turnId: String, winner: EngineResult) {
        when (winner) {
            is EngineResult.Cloud -> conversation.confirmTurn(turnId, AdmissionEvidence.CLOUD_FINAL_SEMANTIC)
            is EngineResult.Local -> conversation.confirmTurn(turnId, AdmissionEvidence.LOCAL_SEMANTIC)
        }
        if (!conversation.isCurrentTurn(turnId)) {
            endRound(turnId, null)
            return
        }
        if (!conversation.onFinalSemantic(turnId)) {
            endRound(turnId, "semantic_not_adopted")
            return
        }
        val outcome = when (winner) {
            is EngineResult.Cloud -> {
                engine.releaseReplyText(turnId)
                responses.dispatchCloud(turnId, winner.reply)
            }
            is EngineResult.Local -> responses.dispatchLocal(turnId, winner.nlu)
        }
        if (outcome == ResponseDispatcher.Outcome.NO_OUTPUT) conversation.onOutputSkipped(turnId)
        setCloudPending(turnId, false)
        endRound(turnId, null)
    }

    fun onPlaybackLifecycle(turnId: String, stage: PlaybackStage) {
        if (turnId.isBlank() || turnId.startsWith("chat:")) return
        when (stage) {
            PlaybackStage.STARTED -> conversation.onPlaybackStarted(turnId)
            PlaybackStage.COMPLETED, PlaybackStage.FAILED, PlaybackStage.INTERRUPTED ->
                conversation.onPlaybackEnded(turnId)
        }
    }

    private fun beginNews(turn: String): Boolean {
        val stream = news ?: return false
        if (!conversation.newsWaiting(turn, true)) return false
        onReplyText("正在整理新闻…")
        stream.begin(turn) { text, speech ->
            if (!conversation.isCurrentTurn(turn) || !conversation.snapshot.value.awaitingNews) return@begin
            if (speech == null) {
                onDocumentReply(turn, text, false)
            } else if (conversation.newsWaiting(turn, false)) {
                onDocumentReply(turn, text, true)
                if (speech.isEmpty()) conversation.onOutputSkipped(turn)
                else if (conversation.isCurrentTurn(turn)) output.speak(turn, speech)
            }
        }
        if (!conversation.isCurrentTurn(turn)) stream.cancel(turn)
        return true
    }

    fun dismissNews() {
        val snapshot = conversation.snapshot.value
        val turn = snapshot.turnId ?: return
        if (snapshot.awaitingNews && conversation.newsWaiting(turn, false)) {
            val received = news?.cancel(turn).orEmpty()
            if (conversation.isCurrentTurn(turn)) onDocumentReply(turn, received.ifBlank { "已停止" }, true)
            conversation.onOutputSkipped(turn)
        }
    }

    fun stopPlayback() {
        dismissNews()
        val turnId = conversation.snapshot.value.turnId
        output.stop(PlaybackInterruptionReason.STOP_ONLY)
        if (turnId != null) conversation.onPlaybackEnded(turnId)
    }

    override fun onRealtimeSpeechStarted() = stopPlayback()

    override fun onRealtimeReply(generation: Long, responseId: String, reply: StreamingAudioReply) {
        val token = RealtimePlaybackToken(generation, responseId)
        responses.dispatchRealtime(token, reply)
    }

    fun exitCurrentDialogue() {
        adoptedInput?.endInteraction()
        finishOpenRounds("dialogue_exited")
        output.stop(PlaybackInterruptionReason.INTERACTION_CLOSED)
        conversation.reset()
    }

    fun dismissFollowUp(interactionId: String, originTurnId: String) {
        if (conversation.dismissFollowUp(interactionId, originTurnId)) finishOpenRounds("listening_expired")
    }

    fun onFollowUpExpired(interactionId: String, expected: DialogueSnapshot? = null) {
        conversation.onFollowUpExpired(interactionId, expected)
        if (conversation.snapshot.value.state == DialogueState.DORMANT) finishOpenRounds("listening_expired")
    }

    fun onInteractionExpired(interactionId: String) {
        if (conversation.snapshot.value.interactionId != interactionId) return
        conversation.onInteractionExpired(interactionId)
        if (conversation.snapshot.value.state == DialogueState.DORMANT) {
            finishOpenRounds("interaction_expired")
            output.stop(PlaybackInterruptionReason.INTERACTION_CLOSED)
        }
    }

    fun resetDialogue() {
        lastInputZone = null
        adoptedInput?.endInteraction()
        finishOpenRounds("dialogue_reset")
        conversation.reset()
    }

    fun close() {
        output.stop(PlaybackInterruptionReason.INTERACTION_CLOSED)
        conversation.reset()
    }

    private fun isCurrentTurn(turnId: String): Boolean =
        turnId.isBlank() || conversation.isCurrentTurn(turnId)

    private fun onConversationState(snapshot: DialogueSnapshot) {
        val followUpCapture = snapshot.followUpOriginTurnId?.let { conversation.captureId }
        if (snapshot != lastDialogueSnapshot || followUpCapture != lastFollowUpCapture) {
            lastFollowUpCapture = followUpCapture
            val old = lastDialogueSnapshot
            if (old.awaitingNews && old.turnId != snapshot.turnId) old.turnId?.let { news?.cancel(it) }
            lastDialogueSnapshot = snapshot
            dialogueIdleJob?.cancel()
            // Playback duration is owned by the player. Only its terminal event opens follow-up.
            dialogueIdleJob = if (snapshot.state == DialogueState.DORMANT ||
                snapshot.state == DialogueState.SPEAKING) null else scope.launch {
                val timeout = if (snapshot.awaitingNews) 20_000L else if (snapshot.state == DialogueState.RESPONDING) {
                    com.autovoice.tts.PlaybackTimeouts.RESPONSE_MS
                } else dialogueIdleTimeoutMs
                delay(timeout)
                if (snapshot.awaitingNews && snapshot.turnId != null) {
                    if (conversation.newsWaiting(snapshot.turnId, false)) {
                        val received = news?.cancel(snapshot.turnId).orEmpty()
                        onDocumentReply(snapshot.turnId, if (received.isBlank()) "新闻生成超时，请重试"
                            else "$received\n\n内容未完整生成", true)
                        conversation.onOutputSkipped(snapshot.turnId)
                    }
                    return@launch
                }
                conversation.expireIfUnchanged(snapshot, followUpCapture) { expiredCaptureId ->
                    snapshot.turnId?.let { endRound(it, "dialogue_idle_timeout") }
                    if (expiredCaptureId.isNotBlank() && expiredCaptureId != snapshot.turnId) {
                        endRound(expiredCaptureId, "dialogue_idle_timeout")
                    }
                    output.stop(PlaybackInterruptionReason.INTERACTION_CLOSED)
                    onDialogueIdleTimeout(snapshot)
                }
            }
        }
        if (snapshot.state == DialogueState.DORMANT) engine.stopRecognition(ALL_INPUT_ZONES)
        engine.setRoute(snapshot.microphoneRoute())
        onDialogueState(snapshot)
    }

    private companion object { const val MAX_TEXT_LENGTH = 2_000 }
}
