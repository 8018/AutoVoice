package com.autovoice.voicebusiness.dialog

import com.autovoice.business.GuardRejection
import java.util.UUID
import kotlinx.coroutines.flow.StateFlow

/**
 * Owns capture admission and the current dialogue record. It does not inspect ASR text, arbitrate
 * semantic candidates, route audio, execute intents or control playback resources.
 */
class ConversationController(
    private val dialogue: DialogueStateMachine = DialogueStateMachine(),
    private val admission: TurnAdmissionGate = TurnAdmissionGate(),
    private val newRecordId: () -> String = { UUID.randomUUID().toString() },
    private val onState: (DialogueSnapshot) -> Unit = {},
    private val onTurnAdmitted: (AdmittedTurn) -> Unit = {},
    private val onPendingVisible: (Boolean) -> Unit = {},
    private val guard: IdentityGuard = IdentityGuard(),
    private val onGuardRejection: (GuardRejection) -> Unit = {},
) {
    val snapshot: StateFlow<DialogueSnapshot> = dialogue.snapshot

    private val lock = Any()
    private val effects = ArrayDeque<() -> Unit>()
    private var drainingEffects = false

    @Volatile
    var captureRecordId: String = ""
        private set

    @Volatile
    private var pendingRecordId: String? = null

    fun onWake(doa: Int? = null): DialogueSnapshot = mutate { queue ->
        admission.reset()
        captureRecordId = ""
        clearPending(queue)
        dialogue.onWake(doa).also { next -> queue.add { onState(next) } }
    }

    /** A typed utterance is a complete input, not a VAD/ASR observation. Publish only PROCESSING. */
    fun beginExplicitText(recordId: String, doa: Int? = null, beforeAdmission: () -> Unit = {}): Boolean = mutate { queue ->
        // A synchronous submission must finish its adoption callbacks before cloud commit.
        // Reject contention instead of waiting for a reentrant listener while holding a lock.
        if (recordId.isBlank() || drainingEffects) return@mutate false
        if (dialogue.snapshot.value.state == DialogueState.DORMANT) dialogue.onWake(doa)
        admission.open(recordId)
        admission.finalizeInput(recordId)
        val admitted = admission.confirmExplicitText(recordId) ?: return@mutate false
        captureRecordId = recordId
        val processing = dialogue.onSpeechCommitted(recordId, inputFinalized = true)
        if (processing.recordId != recordId) return@mutate false
        clearPending(queue)
        queue.add {
            beforeAdmission()
            onTurnAdmitted(admitted)
            onState(processing)
        }
        true
    }

    /** Starts a capture identity without changing the user-visible dialogue state. */
    fun beginCapture(recordId: String = newRecordId()): String = mutate { queue ->
        captureRecordId = recordId
        // Follow-up VAD starts capture before ASR can admit the next record.
        val current = dialogue.snapshot.value
        if (current.followUpOriginRecordId != null) queue.add { onState(current) }
        recordId
    }

    /** VAD/recording may open a candidate, but only ASR or final semantic evidence can admit it. */
    fun openCapture(recordId: String = captureRecordId) = mutate {
        if (recordId.isNotBlank() && recordId == captureRecordId) admission.open(recordId)
    }

    /** Direct/non-VAD inputs receive an identity and an open admission candidate. */
    fun ensureOpenCapture(): String = mutate {
        if (captureRecordId.isBlank()) captureRecordId = newRecordId()
        if (!admission.owns(captureRecordId)) admission.open(captureRecordId)
        captureRecordId
    }

    fun rejectCapture(recordId: String = captureRecordId): Boolean = mutate { queue ->
        val rejected = admission.reject(recordId)
        val current = dialogue.snapshot.value
        queue.add { onState(current) }
        rejected
    }

    private var resetGeneration = 0L

    /** Complete DORMANT side effects (including recognition revocation) before admitting new input. */
    fun reset(afterReset: (() -> Unit)? = null): DialogueSnapshot = mutate { queue ->
        val snapshot = resetLocked(queue)
        val generation = resetGeneration
        if (afterReset != null) queue.add {
            if (synchronized(lock) { generation == resetGeneration && dialogue.snapshot.value == snapshot }) {
                afterReset()
            }
        }
        snapshot
    }

    fun expireIfUnchanged(expected: DialogueSnapshot, expectedFollowUpCapture: String?,
                          onExpired: (recordId: String) -> Unit) = mutate { queue ->
        if (expected.state == DialogueState.DORMANT || dialogue.snapshot.value != expected) return@mutate
        if (expectedFollowUpCapture != null && captureRecordId != expectedFollowUpCapture) return@mutate
        val expiredRecordId = captureRecordId
        queue.add { onExpired(expiredRecordId) }
        resetLocked(queue)
    }

    private fun resetLocked(queue: ArrayDeque<() -> Unit>): DialogueSnapshot {
        resetGeneration++
        admission.reset()
        captureRecordId = ""
        clearPending(queue)
        return dialogue.reset().also { next -> queue.add { onState(next) } }
    }

    /** Hard session deadline is independent of the current dialogue phase. */
    fun onSessionExpired(sessionId: String): DialogueSnapshot = mutate { queue ->
        reject(guard.checkSession(sessionId, dialogue.snapshot.value.sessionId))
        if (dialogue.snapshot.value.sessionId != sessionId) return@mutate dialogue.snapshot.value
        resetLocked(queue)
    }

    /** Close only the listening window opened by the reply that offered the dismissed task. */
    fun dismissFollowUp(sessionId: String, originRecordId: String): Boolean = mutate { queue ->
        val current = dialogue.snapshot.value
        reject(guard.checkSession(sessionId, current.sessionId))
        if (current.sessionId != sessionId || current.state != DialogueState.LISTENING ||
            current.recordId != null || current.followUpOriginRecordId != originRecordId
        ) return@mutate false
        resetLocked(queue)
        true
    }

    fun onFollowUpExpired(sessionId: String, expected: DialogueSnapshot? = null): DialogueSnapshot = mutate { queue ->
        val current = dialogue.snapshot.value
        reject(guard.checkSession(sessionId, current.sessionId))
        if (current.sessionId != sessionId || current.state != DialogueState.LISTENING ||
            current.recordId != null || (expected != null && current != expected)
        ) return@mutate current
        resetLocked(queue)
    }

    fun onThinkingExpired(recordId: String): DialogueSnapshot = mutate { queue ->
        val current = dialogue.snapshot.value
        reject(guard.checkRecord(current.sessionId, recordId, current.sessionId, current.recordId))
        if (current.recordId == recordId && current.state == DialogueState.PROCESSING) {
            admission.reset()
            captureRecordId = ""
            clearPending(queue)
        }
        dialogue.onThinkingExpired(recordId).also { next -> queue.add { onState(next) } }
    }

    /**
     * Confirms a capture using evidence produced by ASR/NLU. Repeated evidence for the current
     * record is idempotent and never moves SPEAKING or a settled response back to LISTENING.
     */
    fun confirmTurn(recordId: String, evidence: AdmissionEvidence): Boolean = mutate { queue ->
        if (recordId.isBlank()) return@mutate false
        val current = dialogue.snapshot.value
        // An open capture is only technical evidence, not permission to start a session.
        // Exit/reset/expiry can race a late ASR or NLU callback from that capture.
        if (current.state == DialogueState.DORMANT) {
            reject(guard.checkSession(null, current.sessionId))
            return@mutate false
        }
        if (dialogue.isCurrentRecord(recordId)) return@mutate true
        if (!admission.owns(recordId)) {
            reject(guard.checkRecord(current.sessionId, recordId, current.sessionId, current.recordId))
            return@mutate false
        }
        val admitted = when (evidence) {
            AdmissionEvidence.LOCAL_ASR, AdmissionEvidence.CLOUD_ASR ->
                admission.confirmAsr(recordId, evidence)
            AdmissionEvidence.LOCAL_SEMANTIC, AdmissionEvidence.CLOUD_FINAL_SEMANTIC ->
                admission.confirmSemantic(recordId, evidence)
            AdmissionEvidence.EXPLICIT_TEXT -> admission.confirmExplicitText(recordId)
        } ?: return@mutate dialogue.isCurrentRecord(recordId)
        val listening = dialogue.onSpeechCommitted(admitted.recordId, admission.isInputFinalized(admitted.recordId))
        queue.add { onTurnAdmitted(admitted) }
        queue.add { onState(listening) }
        if (pendingRecordId != null && pendingRecordId != admitted.recordId) {
            pendingRecordId = null
            queue.add { onPendingVisible(false) }
        }
        true
    }

    /** Record-level input endpoint. It may arrive before ASR confirms this capture. */
    fun onInputFinalized(recordId: String): Boolean = mutate { queue ->
        if (!admission.finalizeInput(recordId)) return@mutate false
        if (dialogue.isCurrentRecord(recordId)) {
            val before = dialogue.snapshot.value
            val after = dialogue.onInputFinalized(recordId)
            if (after != before) queue.add { onState(after) }
        }
        true
    }

    fun setPending(recordId: String, pending: Boolean): Boolean = mutate { queue ->
        if (recordId.isBlank()) return@mutate false
        if (pending) {
            // A pending signal may arrive after a newer record was admitted. It must not replace the
            // pending owner or hide the newer record's UI state merely because it arrived later.
            if (!isVisibleLocked(recordId)) return@mutate false
            val current = dialogue.snapshot.value
            if (current.recordId == recordId && current.state != DialogueState.LISTENING &&
                current.state != DialogueState.PROCESSING
            ) return@mutate false
            pendingRecordId = recordId
            queue.add { onPendingVisible(true) }
            true
        } else {
            // Only the owner may clear the pending indicator. A stale result from another record is
            // ignored rather than clearing the current record's processing state.
            if (pendingRecordId != recordId) return@mutate false
            pendingRecordId = null
            queue.add { onPendingVisible(false) }
            true
        }
    }

    /** Marks a final semantic only when it still belongs to the locally current record. */
    fun onFinalSemantic(recordId: String): Boolean = mutate { queue ->
        val current = dialogue.snapshot.value
        reject(guard.checkRecord(current.sessionId, recordId, current.sessionId, current.recordId))
        if (!dialogue.isCurrentRecord(recordId)) return@mutate false
        val state = current.state
        if (state != DialogueState.LISTENING && state != DialogueState.PROCESSING) return@mutate false
        val responding = dialogue.onFinalSemantic(recordId)
        if (pendingRecordId == recordId) {
            pendingRecordId = null
            queue.add { onPendingVisible(false) }
        }
        queue.add { onState(responding) }
        true
    }

    fun onPlaybackStarted(recordId: String): DialogueSnapshot = mutate { queue ->
        val current = dialogue.snapshot.value
        reject(guard.checkPlayback(current.sessionId, recordId, current.sessionId, current.recordId))
        dialogue.onPlaybackStarted(recordId).also { next -> queue.add { onState(next) } }
    }

    fun onPlaybackEnded(recordId: String): DialogueSnapshot = mutate { queue ->
        val before = dialogue.snapshot.value
        reject(guard.checkPlayback(before.sessionId, recordId, before.sessionId, before.recordId))
        dialogue.onPlaybackEnded(recordId).also { next ->
            if (next != before) {
                admission.retire(recordId)
                if (captureRecordId == recordId) captureRecordId = ""
                queue.add { onState(next) }
            }
        }
    }

    /** Business completed without requesting audio; playback cannot drive the next state. */
    fun onOutputSkipped(recordId: String): DialogueSnapshot = mutate { queue ->
        val before = dialogue.snapshot.value
        reject(guard.checkPlayback(before.sessionId, recordId, before.sessionId, before.recordId))
        dialogue.onOutputSkipped(recordId).also { next ->
            if (next != before) {
                admission.retire(recordId)
                if (captureRecordId == recordId) captureRecordId = ""
                queue.add { onState(next) }
            }
        }
    }

    fun isCurrentRecord(recordId: String): Boolean = synchronized(lock) {
        dialogue.isCurrentRecord(recordId)
    }

    /** True while [recordId] is an admission candidate that has not been settled/retired. */
    fun ownsRecord(recordId: String): Boolean = synchronized(lock) {
        recordId.isNotBlank() && admission.owns(recordId)
    }

    /** A new capture may publish while the previous record is speaking. Its own adopted
     * semantic result closes the transcript, even while the record remains current for playback. */
    fun publishTranscript(recordId: String, realtime: Boolean, publish: () -> Unit): Unit = mutate { queue ->
        val current = dialogue.snapshot.value
        if (current.state == DialogueState.DORMANT) return@mutate
        if (recordId == current.recordId &&
            (current.state == DialogueState.RESPONDING || current.state == DialogueState.SPEAKING)) return@mutate
        if (realtime || (recordId == captureRecordId && admission.owns(recordId))) queue.add(publish)
    }

    fun publishReplyCaption(recordId: String, publish: () -> Unit): Unit = mutate { queue ->
        val current = dialogue.snapshot.value
        reject(guard.checkRecord(current.sessionId, recordId, current.sessionId, current.recordId))
        if (dialogue.isCurrentRecord(recordId)) queue.add(publish)
    }

    fun isVisible(recordId: String): Boolean = synchronized(lock) { isVisibleLocked(recordId) }

    private fun isVisibleLocked(recordId: String): Boolean =
        recordId.isNotBlank() &&
            (admission.owns(recordId) || dialogue.snapshot.value.recordId == recordId)

    private fun clearPending(queue: ArrayDeque<() -> Unit>) {
        pendingRecordId = null
        queue.add { onPendingVisible(false) }
    }

    private fun reject(rejection: GuardRejection?) {
        rejection?.let(onGuardRejection)
    }

    /** State mutations are serialized; callbacks drain later in the same order without holding [lock]. */
    private fun <T> mutate(block: (ArrayDeque<() -> Unit>) -> T): T {
        var shouldDrain = false
        val result = synchronized(lock) {
            block(effects).also {
                if (!drainingEffects && effects.isNotEmpty()) {
                    drainingEffects = true
                    shouldDrain = true
                }
            }
        }
        if (shouldDrain) drainEffects()
        return result
    }

    private fun drainEffects() {
        while (true) {
            val effect = synchronized(lock) {
                if (effects.isEmpty()) {
                    drainingEffects = false
                    null
                } else {
                    effects.removeFirst()
                }
            } ?: return
            try {
                effect()
            } catch (error: Throwable) {
                synchronized(lock) { drainingEffects = false }
                throw error
            }
        }
    }
}
