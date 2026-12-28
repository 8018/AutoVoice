package com.autovoice.dm

import com.autovoice.business.api.AdoptedInputHandler
import com.autovoice.business.api.BusinessCommand
import com.autovoice.business.api.BusinessHandler
import com.autovoice.business.api.BusinessResult
import com.autovoice.business.api.DialogueTask
import com.autovoice.business.api.DmEffect
import com.autovoice.business.api.DmReceipt
import com.autovoice.business.api.GuardRejection
import com.autovoice.business.api.GuardRejectionReason
import com.autovoice.business.api.ListeningPolicy
import com.autovoice.business.api.PlaybackStop
import com.autovoice.business.api.StreamingDocumentOutput
import com.autovoice.business.api.TaskKey
import com.autovoice.business.api.TaskEnd
import com.autovoice.business.api.TaskEndReason
import com.autovoice.tts.api.PlaybackInterruptionReason
import com.autovoice.tts.api.PlaybackStage
import com.autovoice.tts.api.RealtimePlaybackToken
import com.autovoice.tts.api.TtsOutput
import com.autovoice.dm.dialog.AdmissionEvidence
import com.autovoice.dm.dialog.ConversationController
import com.autovoice.dm.dialog.DialogueSnapshot
import com.autovoice.dm.dialog.DialogueState
import com.autovoice.dm.dialog.IdentityGuard
import com.autovoice.dm.dialog.TaskCoordinator
import com.autovoice.dm.dialog.microphoneRoute
import com.autovoice.dm.effect.EffectDispatcher
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.AudioStreamEnd
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voiceengine.api.ALL_INPUT_ZONES
import com.autovoice.voiceengine.api.AsrEvent
import com.autovoice.voiceengine.api.CaptureEvent
import com.autovoice.voiceengine.api.EngineDialoguePort
import com.autovoice.voiceengine.api.EngineEvents
import com.autovoice.voiceengine.api.EngineResult
import com.autovoice.voiceengine.api.MONO_INPUT_ZONE
import com.autovoice.voiceengine.api.MicrophoneRoute
import com.autovoice.voiceengine.api.RecognitionSource
import com.autovoice.voiceengine.api.TextSubmission
import com.autovoice.voiceengine.api.WakeEvent
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Business-side owner of dialogue, semantic adoption, response routing and playback policy.
 * ASR, NLU and arbitration may complete late; only this owner decides whether their output is
 * still usable in the active session. It does not own capture or candidate production.
 *
 * A service instance is self-contained: it has no static/singleton dialogue state. Switching
 * input zone is routed through [onInputZoneChanged] so the access layer can apply its own
 * channel policy while the DM keeps only single-session rules.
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
    private val documents: StreamingDocumentOutput? = null,
    private val onDocumentReply: (String, String, Boolean) -> Unit = { _, text, _ -> onReplyText(text) },
    private val onCloudPending: (Boolean) -> Unit = {},
    private val onDialogueState: (DialogueSnapshot) -> Unit = {},
    private val finishOpenRounds: (String) -> Unit = {},
    private val endRound: (String, String?) -> Unit = { _, _ -> },
    private val onDialogueIdleTimeout: (DialogueSnapshot) -> Unit = {},
    private val onCurrentTextFailure: () -> Unit = {},
    private val adoptedInput: AdoptedInputHandler? = null,
    private val onInputZoneChanged: () -> Unit = { adoptedInput?.endInteraction() },
    private val onGuardRejection: (GuardRejection) -> Unit = {},
    private val onTaskChanged: (DialogueTask<Any>?, TaskEnd?) -> Unit = { _, _ -> },
    effectDispatcher: EffectDispatcher? = null,
) : EngineEvents {
    private val output = tts
    private val effects = effectDispatcher ?: EffectDispatcher(output, engine, business)
    private val streamCompletions = ConcurrentHashMap<String, (AudioStreamEnd) -> Unit>()
    // The listen window can expire while a displayed task is still answerable.
    @Volatile private var lastInputZone: Int? = null
    @Volatile private var streamingRecordId: String? = null
    @Volatile private var streamingTask: TaskKey? = null
    @Volatile private var externalTaskKey: TaskKey? = null
    private var externalTaskJob: Job? = null
    @Volatile private var lastKnownSessionId: String? = null
    // Only the acknowledgement of a committed exit may outlive its own session reset.
    @Volatile private var boundaryReply: Pair<String, String>? = null
    private var dialogueIdleJob: Job? = null
    private var lastDialogueSnapshot = DialogueSnapshot()
    private var lastFollowUpCapture: String? = null
    private val guard = IdentityGuard()
    private val tasks = TaskCoordinator<Any>(onChanged = ::dispatchTaskChange)
    internal val activeTask get() = tasks.active
    @Volatile private var admittedText: Pair<String, String?>? = null

    fun taskPorts(domain: String) = tasks.factory(
        domain,
        session = { conversation.snapshot.value.sessionId ?: lastKnownSessionId ?: "disconnected" },
        acceptsInput = { conversation.snapshot.value.recordId == it },
        admittedText = { record, session ->
            admittedText == (record to session) && conversation.snapshot.value.recordId == record
        },
    )

    private val recordSessions = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 64
    }

    init {
        effects.observeTaskPresented { effect ->
            val task = effect.payload as? DialogueTask<Any>
            onTaskChanged(task, null)
        }
        effects.observeTaskEnded { end -> onTaskChanged(null, end) }
        effects.observeStreamCompleted { effect, end ->
            streamCompletions.remove(effect.recordId)?.invoke(end)
        }
    }

    val conversation = ConversationController(
        onState = ::onConversationState,
        onTurnAdmitted = { admitted ->
            boundaryReply = null
            engine.confirmTurn(admitted.recordId)
            stopPlaybackByEffect(PlaybackInterruptionReason.NEW_TURN)
            onTurnAdmitted(admitted.recordId)
        },
        onPendingVisible = onCloudPending,
        onGuardRejection = ::reportGuardRejection,
    )

    private fun executeBusinessAsync(
        command: BusinessCommand,
        sessionId: String?,
        onResult: (BusinessResult) -> Unit,
        realtime: Boolean = false,
    ) {
        if (sessionId == null) {
            onResult(BusinessResult.rejected())
            return
        }
        effects.dispatchIf(
            DmEffect.ExecuteBusiness(sessionId, command.recordId, command.intent),
            { realtime || ownsEffect(sessionId, command.recordId) },
        ) { receipts, _ ->
            val result = receipts.filterIsInstance<DmReceipt.BusinessCompleted>().lastOrNull()?.result
                ?: BusinessResult.failed()
            if (!realtime && result.sessionBoundary) boundaryReply = sessionId to command.recordId
            onResult(result)
        }
    }

    private val responses = ResponseDispatcher(
        output = output,
        business = BusinessHandler { BusinessResult.rejected() },
        onExecution = onExecution,
        onFailure = onExecutionFailure,
        isCurrentRecord = ::isCurrentRecord,
        onRecognized = onRecognizedText,
        adoptedInput = adoptedInput,
        onReplyText = onReplyText,
        onDocumentReply = onDocumentReply,
        beginDocument = ::beginDocument,
        beginExternalStream = ::beginExternalStream,
        speakDelegate = ::emitSpeak,
        playDelegate = ::emitAudio,
        playStreamDelegate = ::emitStream,
        deferBusiness = { command, onResult ->
            executeBusinessAsync(command, conversation.snapshot.value.sessionId, onResult)
        },
        realtimeBusiness = { command, generation, onResult ->
            executeBusinessAsync(
                command, conversation.snapshot.value.sessionId ?: "realtime:$generation", onResult, realtime = true,
            )
        },
    )

    private val realtimeSubscription = effects.observeRealtimeCompleted { effect, end ->
        responses.completeRealtime(RealtimePlaybackToken(effect.playbackGeneration, effect.responseId), end)
    }

    @Synchronized
    override fun onWake(event: WakeEvent) = tasks.switchSession(TaskEndReason.ABORTED) {
        finishOpenRounds("new_interaction")
        val previous = lastInputZone
        if (previous != null && previous != event.doa) onInputZoneChanged()
        else if (event.keyword.isNotBlank() || conversation.snapshot.value.state == DialogueState.DORMANT)
            adoptedInput?.resetMemory()
        lastInputZone = event.doa
        engine.restartRecognitionForWake(event.doa)
        conversation.onWake(event.doa)
    }

    /** Business admission owns the record; the engine port only produces its cloud candidate. */
    fun submitText(rawText: String, onAccepted: (String) -> Unit = {}): TextSubmission {
        val text = rawText.trim()
        if (text.isEmpty() || text.length > MAX_TEXT_LENGTH) return TextSubmission.BUSY
        val recordId = UUID.randomUUID().toString()
        if (conversation.snapshot.value.state == DialogueState.DORMANT) adoptedInput?.resetMemory()
        adoptedInput?.capture(recordId, text)
        val reservation = engine.reserveText(recordId, text)
        if (reservation != TextSubmission.ACCEPTED) return reservation
        var committed = false
        try {
            val zone = lastInputZone
            val admitted = conversation.beginExplicitText(recordId, zone) {
                finishOpenRounds("new_explicit_text")
                engine.startRecognition(zone ?: MONO_INPUT_ZONE)
            }
            if (!admitted) return TextSubmission.BUSY
            // Capture precedes reservation. Only this admitted text can cross the wake boundary.
            admittedText = recordId to conversation.snapshot.value.sessionId
            tasks.abortActive(TaskEndReason.REPLACED)
            rememberRecord(recordId)
            onAccepted(recordId)
            onRecognizedText(text)
            committed = engine.commitText(recordId)
            return if (committed) TextSubmission.ACCEPTED else TextSubmission.BUSY
        } finally {
            if (!committed) {
                engine.cancelText(recordId)
                if (conversation.isCurrentRecord(recordId)) conversation.onThinkingExpired(recordId)
            }
        }
    }

    override fun onTextFailure(recordId: String): Boolean {
        if (recordRejection(recordId) != null) return false
        if (!conversation.isCurrentRecord(recordId)) return false
        conversation.onThinkingExpired(recordId)
        endRound(recordId, "text_request_failed")
        onCurrentTextFailure()
        return true
    }

    override fun onCapture(event: CaptureEvent) {
        val recordId = event.capture.recordId
        when (event) {
            is CaptureEvent.Started -> {
                val zone = event.capture.doa
                val current = conversation.snapshot.value
                if (current.state != DialogueState.DORMANT && current.doa != zone) {
                    tasks.switchSession(TaskEndReason.ABORTED) {
                        if (lastInputZone != null && lastInputZone != zone) {
                            onInputZoneChanged()
                            finishOpenRounds("input_zone_changed")
                        }
                        lastInputZone = zone
                        conversation.onWake(zone)
                    }
                }
                rememberRecord(recordId)
                adoptedInput?.capture(recordId)
                conversation.beginCapture(recordId)
                if (event.interruptPlayback) stopPlaybackByEffect(PlaybackInterruptionReason.NEW_TURN)
            }
            is CaptureEvent.Opened -> conversation.openCapture(recordId)
            is CaptureEvent.Finalized -> conversation.onInputFinalized(recordId)
            is CaptureEvent.Cancelled -> conversation.rejectCapture(recordId)
        }
    }

    override fun setCloudPending(recordId: String, pending: Boolean) {
        conversation.setPending(recordId, pending)
    }

    override fun onRecognized(event: AsrEvent) {
        if (event.text.isBlank()) return
        val currentSession = conversation.snapshot.value.sessionId
        val eventSession = synchronized(recordSessions) { recordSessions[event.recordId] }
        if (eventSession != null) {
            guard.checkSession(eventSession, currentSession)?.let {
                reportGuardRejection(it)
                return
            }
        }
        if (event.isFinal && event.source == RecognitionSource.CLOUD && !event.realtime) {
            adoptedInput?.transcript(event.recordId, event.text)
        }
        conversation.publishTranscript(event.recordId, event.realtime) { onRecognizedText(event.text) }
    }

    override fun onReplyCaption(recordId: String, text: String) {
        if (text.isNotBlank()) conversation.publishReplyCaption(recordId) { onReplyText(text) }
    }

    override fun onAsrTurnEstablished(recordId: String, source: RecognitionSource) {
        val currentSession = conversation.snapshot.value.sessionId
        val eventSession = synchronized(recordSessions) { recordSessions[recordId] }
        if (eventSession != null) {
            guard.checkSession(eventSession, currentSession)?.let {
                reportGuardRejection(it)
                return
            }
        }
        val evidence = when (source) {
            RecognitionSource.LOCAL -> AdmissionEvidence.LOCAL_ASR
            RecognitionSource.CLOUD -> AdmissionEvidence.CLOUD_ASR
        }
        if (recordId.isNotBlank()) conversation.confirmTurn(recordId, evidence)
    }

    override fun onTurnUnrecognized(recordId: String): Boolean {
        recordRejection(recordId)?.let { reportGuardRejection(it); return false }
        if (!conversation.isCurrentRecord(recordId)) return false
        conversation.onThinkingExpired(recordId)
        endRound(recordId, "unrecognized_command")
        return true
    }

    override fun onTurnResult(recordId: String, winner: EngineResult) {
        val rejection = recordRejection(recordId)
        if (rejection != null) {
            reportGuardRejection(rejection)
            endRound(recordId, null)
            return
        }
        when (winner) {
            is EngineResult.Cloud -> conversation.confirmTurn(recordId, AdmissionEvidence.CLOUD_FINAL_SEMANTIC)
            is EngineResult.Local -> conversation.confirmTurn(recordId, AdmissionEvidence.LOCAL_SEMANTIC)
        }
        if (!conversation.isCurrentRecord(recordId)) {
            endRound(recordId, null)
            return
        }
        if (!conversation.onFinalSemantic(recordId)) {
            endRound(recordId, "semantic_not_adopted")
            return
        }
        val complete: (ResponseDispatcher.Outcome) -> Unit = { outcome ->
            if (outcome == ResponseDispatcher.Outcome.NO_OUTPUT) conversation.onOutputSkipped(recordId)
            setCloudPending(recordId, false)
            endRound(recordId, null)
        }
        when (winner) {
            is EngineResult.Cloud -> {
                engine.releaseReplyText(recordId)
                responses.dispatchCloud(recordId, winner.reply, complete)
            }
            is EngineResult.Local -> responses.dispatchLocal(recordId, winner.nlu, complete)
        }
    }

    fun onPlaybackLifecycle(recordId: String, stage: PlaybackStage) {
        if (recordId.isBlank() || recordId.startsWith("chat:")) return
        recordRejection(recordId)?.let { reportGuardRejection(it); return }
        val sessionId = conversation.snapshot.value.sessionId ?: return
        val receipt = when (stage) {
            PlaybackStage.STARTED -> DmReceipt.PlaybackStarted(sessionId, recordId)
            PlaybackStage.COMPLETED, PlaybackStage.INTERRUPTED -> DmReceipt.PlaybackEnded(sessionId, recordId)
            PlaybackStage.FAILED -> DmReceipt.PlaybackFailed(sessionId, recordId)
        }
        applyPlaybackReceipt(receipt)
    }

    private fun applyPlaybackReceipt(receipt: DmReceipt) {
        when (receipt) {
            is DmReceipt.PlaybackStarted -> conversation.onPlaybackStarted(receipt.recordId)
            is DmReceipt.PlaybackEnded, is DmReceipt.PlaybackFailed ->
                conversation.onPlaybackEnded(receipt.recordId)
            else -> Unit
        }
    }

    private fun startStream(recordId: String, domain: String): TaskKey? {
        val sessionId = conversation.snapshot.value.sessionId ?: return null
        return tasks.startExecuting(sessionId, recordId, domain, recordId, ::ownsEffect)?.key
    }

    private fun beginDocument(recordId: String): Boolean {
        val stream = documents ?: return false
        streamingTask = startStream(recordId, "document") ?: return false
        streamingRecordId = recordId
        armDialogueTimeout(conversation.snapshot.value, lastFollowUpCapture)
        onReplyText("正在整理内容…")
        stream.begin(recordId) { text, speech ->
            if (!conversation.isCurrentRecord(recordId) || streamingRecordId != recordId) return@begin
            if (speech == null) {
                onDocumentReply(recordId, text, false)
            } else {
                streamingRecordId = null
                streamingTask?.let { tasks.finish(it, TaskEndReason.COMPLETED) }
                streamingTask = null
                onDocumentReply(recordId, text, true)
                if (speech.isEmpty()) conversation.onOutputSkipped(recordId)
                else if (conversation.isCurrentRecord(recordId)) {
                    emitSpeak(recordId, speech)
                    armDialogueTimeout(conversation.snapshot.value, lastFollowUpCapture)
                }
            }
        }
        if (!conversation.isCurrentRecord(recordId)) {
            stream.cancel(recordId)
            streamingRecordId = null
            streamingTask?.let { tasks.finish(it, TaskEndReason.ABORTED) }
            streamingTask = null
        }
        return true
    }

    /** A domain-owned stream (for example a generated guide) joins the same single task slot. */
    fun beginExternalStream(recordId: String): Boolean {
        val key = startStream(recordId, "external_stream") ?: return false
        externalTaskKey = key
        externalTaskJob?.cancel()
        externalTaskJob = scope.launch {
            delay(EXTERNAL_STREAM_TIMEOUT_MS)
            if (tasks.active?.key == key) tasks.finish(key, TaskEndReason.EXPIRED)
        }
        return true
    }

    fun completeExternalStream(recordId: String, failed: Boolean = false) {
        val task = tasks.active ?: return
        if (task.domain != "external_stream" || task.key.originRecordId != recordId) return
        val key = externalTaskKey
        if (key == null || key != task.key) return
        externalTaskJob?.cancel()
        tasks.finish(key, if (failed) TaskEndReason.FAILED else TaskEndReason.COMPLETED)
        externalTaskKey = null
    }

    /** Generic interruption point for the currently streaming document. */
    fun dismissDocument() {
        val recordId = streamingRecordId ?: return
        streamingRecordId = null
        streamingTask?.let { tasks.finish(it, TaskEndReason.CANCELLED) }
        streamingTask = null
        val received = documents?.cancel(recordId).orEmpty()
        if (conversation.isCurrentRecord(recordId)) {
            onDocumentReply(recordId, received.ifBlank { "已停止" }, true)
        }
        conversation.onOutputSkipped(recordId)
    }

    fun stopPlayback() {
        dismissDocument()
        val recordId = conversation.snapshot.value.recordId
        stopPlaybackByEffect(PlaybackInterruptionReason.STOP_ONLY)
        if (recordId != null) conversation.onPlaybackEnded(recordId)
    }

    override fun onRealtimeSpeechStarted() = stopPlayback()

    override fun onRealtimeReply(generation: Long, responseId: String, reply: StreamingAudioReply) {
        effects.dispatch(DmEffect.StreamRealtimeAudio(
            "realtime:$generation", responseId, generation, reply,
        ))
    }

    fun exitCurrentDialogue() = tasks.switchSession(TaskEndReason.CANCELLED) {
        adoptedInput?.endInteraction()
        finishOpenRounds("dialogue_exited")
        stopPlaybackByEffect(PlaybackInterruptionReason.INTERACTION_CLOSED)
        conversation.reset()
    }

    fun dismissFollowUp(sessionId: String, originRecordId: String) {
        if (conversation.dismissFollowUp(sessionId, originRecordId)) finishOpenRounds("listening_expired")
    }

    fun onFollowUpExpired(sessionId: String, expected: DialogueSnapshot? = null) {
        conversation.onFollowUpExpired(sessionId, expected)
        if (conversation.snapshot.value.state == DialogueState.DORMANT) finishOpenRounds("listening_expired")
    }

    fun onSessionExpired(sessionId: String) {
        conversation.onSessionExpired(sessionId)
        if (conversation.snapshot.value.state == DialogueState.DORMANT) {
            finishOpenRounds("session_expired")
            stopPlaybackByEffect(PlaybackInterruptionReason.INTERACTION_CLOSED)
        }
    }

    fun resetDialogue(afterReset: (() -> Unit)? = null) = tasks.switchSession(TaskEndReason.CANCELLED) {
        lastInputZone = null
        adoptedInput?.endInteraction()
        finishOpenRounds("dialogue_reset")
        conversation.reset(afterReset)
    }

    fun close() {
        tasks.close()
        stopPlaybackByEffect(PlaybackInterruptionReason.INTERACTION_CLOSED)
        conversation.reset()
        streamCompletions.clear()
        realtimeSubscription.close()
    }

    private fun isCurrentRecord(recordId: String): Boolean =
        recordId.isBlank() || conversation.isCurrentRecord(recordId)

    private fun rememberRecord(recordId: String) {
        val sessionId = conversation.snapshot.value.sessionId ?: return
        synchronized(recordSessions) { recordSessions[recordId] = sessionId }
    }

    /**
     * Classifies a late record event using the session in which that record was captured. A
     * retired session reports STALE_SESSION; a retired record in the live session reports
     * STALE_RECORD.
     */
    private fun recordRejection(recordId: String): GuardRejection? {
        if (recordId.isBlank()) {
            return GuardRejection(GuardRejectionReason.STALE_RECORD, null, recordId)
        }
        val current = conversation.snapshot.value
        val eventSession = synchronized(recordSessions) { recordSessions[recordId] }
        if (eventSession != null) {
            guard.checkSession(eventSession, current.sessionId)?.let { return it }
        }
        return guard.checkRecord(
            eventSession ?: current.sessionId,
            recordId,
            current.sessionId,
            current.recordId,
            pendingRecordId = recordId.takeIf(conversation::ownsRecord),
        )
    }

    private fun reportGuardRejection(rejection: GuardRejection) {
        onGuardRejection(rejection)
    }

    private fun dispatchTaskChange(task: DialogueTask<Any>?, end: TaskEnd?) {
        if (task != null) {
            effects.dispatch(listOf(
                DmEffect.PresentTask(task.key, task.domain, task),
                DmEffect.PublishContext(task.key, contextFacts(task)),
            ))
        } else if (end != null) {
            effects.dispatch(listOf(
                DmEffect.CloseContext(end.key),
                DmEffect.EndTask(end),
            ))
        }
    }

    /** Safe, domain-neutral projection; domain adapters may replace it with a richer snapshot. */
    private fun contextFacts(task: DialogueTask<Any>): Map<String, Any> = buildMap {
        put("domain", task.domain)
        put("status", task.status.name)
        put("ver", task.key.ver)
        task.expectation?.let { put("expectation", it.kind) }
    }

    private fun currentSessionId(): String? =
        conversation.snapshot.value.sessionId ?: lastKnownSessionId

    private fun ownsEffect(sessionId: String, recordId: String): Boolean =
        conversation.snapshot.value.let { it.sessionId == sessionId && it.recordId == recordId }

    private fun emitSpeak(recordId: String, text: String) {
        val sessionId = currentSessionId()
        if (sessionId != null && text.isNotBlank()) {
            effects.dispatchIf(DmEffect.Speak(sessionId, recordId, text = text),
                { ownsEffect(sessionId, recordId) ||
                    (conversation.snapshot.value.state == DialogueState.DORMANT &&
                        boundaryReply == (sessionId to recordId)) })
        } else {
            output.speak(recordId, text)
        }
    }

    private fun emitAudio(recordId: String, reply: AudioReply) {
        val sessionId = currentSessionId()
        if (sessionId != null) {
            effects.dispatchIf(DmEffect.Speak(sessionId, recordId, audioReply = reply),
                { ownsEffect(sessionId, recordId) })
        } else {
            output.play(recordId, reply)
        }
    }

    private fun emitStream(
        recordId: String,
        reply: StreamingAudioReply,
        onComplete: (AudioStreamEnd) -> Unit,
    ) {
        val sessionId = currentSessionId()
        if (sessionId != null) {
            streamCompletions[recordId] = onComplete
            effects.dispatchIf(DmEffect.StreamAudio(sessionId, recordId, reply), {
                ownsEffect(sessionId, recordId).also { current ->
                    if (!current) streamCompletions.remove(recordId, onComplete)
                }
            })
        } else {
            output.playStream(recordId, reply, onComplete)
        }
    }

    private fun stopPlaybackByEffect(reason: PlaybackInterruptionReason) {
        val sessionId = currentSessionId()
        if (sessionId == null) {
            output.stop(reason)
            return
        }
        val effectReason = when (reason) {
            PlaybackInterruptionReason.NEW_TURN -> PlaybackStop.NEW_TURN
            PlaybackInterruptionReason.STOP_ONLY -> PlaybackStop.STOP_ONLY
            PlaybackInterruptionReason.INTERACTION_CLOSED -> PlaybackStop.INTERACTION_CLOSED
            else -> {
                output.stop(reason)
                return
            }
        }
        effects.dispatch(DmEffect.StopPlayback(sessionId, effectReason))
    }

    private fun applyListeningPolicy(snapshot: DialogueSnapshot) {
        val route = snapshot.microphoneRoute()
        val sessionId = snapshot.sessionId ?: lastKnownSessionId
        if (sessionId == null) {
            engine.setRoute(route)
            return
        }
        val policy = when (route) {
            MicrophoneRoute.Idle -> ListeningPolicy.IDLE
            MicrophoneRoute.Turn -> ListeningPolicy.TURN
            is MicrophoneRoute.FollowUp -> ListeningPolicy.FOLLOW_UP
        }
        val recordId = if (route is MicrophoneRoute.FollowUp) route.originRecordId else snapshot.recordId
        effects.dispatch(DmEffect.SetListeningPolicy(sessionId, recordId, policy))
    }

    private fun onConversationState(snapshot: DialogueSnapshot) {
        if (snapshot.sessionId != null) lastKnownSessionId = snapshot.sessionId
        streamingRecordId?.let { active ->
            if (!conversation.isCurrentRecord(active)) {
                documents?.cancel(active)
                streamingRecordId = null
                streamingTask?.let { tasks.finish(it, TaskEndReason.ABORTED) }
                streamingTask = null
            }
        }
        externalTaskJob?.takeIf { externalTaskKey == null || tasks.active?.key != externalTaskKey }?.cancel()
        val followUpCapture = snapshot.followUpOriginRecordId?.let { conversation.captureRecordId }
        if (snapshot != lastDialogueSnapshot || followUpCapture != lastFollowUpCapture) {
            lastFollowUpCapture = followUpCapture
            lastDialogueSnapshot = snapshot
            armDialogueTimeout(snapshot, followUpCapture)
        }
        if (snapshot.state == DialogueState.DORMANT) engine.stopRecognition(ALL_INPUT_ZONES)
        applyListeningPolicy(snapshot)
        onDialogueState(snapshot)
    }

    private fun armDialogueTimeout(snapshot: DialogueSnapshot, followUpCapture: String?) {
        dialogueIdleJob?.cancel()
        val streaming = streamingRecordId != null && streamingRecordId == snapshot.recordId &&
            snapshot.state == DialogueState.RESPONDING
        // Playback duration is owned by the player. Only its terminal event opens follow-up.
        dialogueIdleJob = if (snapshot.state == DialogueState.DORMANT ||
            snapshot.state == DialogueState.SPEAKING) null else scope.launch {
            val timeout = if (streaming) STREAM_TIMEOUT_MS else if (snapshot.state == DialogueState.RESPONDING) {
                com.autovoice.tts.api.PlaybackTimeouts.RESPONSE_MS
            } else dialogueIdleTimeoutMs
            delay(timeout)
            if (streaming && snapshot.recordId != null) {
                val recordId = snapshot.recordId
                if (streamingRecordId == recordId) {
                    streamingRecordId = null
                    streamingTask?.let { tasks.finish(it, TaskEndReason.EXPIRED) }
                    streamingTask = null
                    val received = documents?.cancel(recordId).orEmpty()
                    onDocumentReply(
                        recordId,
                        if (received.isBlank()) "内容生成超时，请重试" else "$received\n\n内容未完整生成",
                        true,
                    )
                    conversation.onOutputSkipped(recordId)
                }
                return@launch
            }
            conversation.expireIfUnchanged(snapshot, followUpCapture) { expiredRecordId ->
                snapshot.recordId?.let { endRound(it, "dialogue_idle_timeout") }
                if (expiredRecordId.isNotBlank() && expiredRecordId != snapshot.recordId) {
                    endRound(expiredRecordId, "dialogue_idle_timeout")
                }
                stopPlaybackByEffect(PlaybackInterruptionReason.INTERACTION_CLOSED)
                onDialogueIdleTimeout(snapshot)
            }
        }
    }

    private companion object {
        const val MAX_TEXT_LENGTH = 2_000
        const val STREAM_TIMEOUT_MS = 20_000L
        const val EXTERNAL_STREAM_TIMEOUT_MS = 60_000L
    }
}
