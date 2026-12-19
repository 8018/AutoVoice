package com.autovoice.voicebusiness.dialog

import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** User-visible interaction phase. ASR, NLU and arbitration never own this state. */
enum class DialogueState {
    DORMANT,
    LISTENING,
    PROCESSING,
    RESPONDING,
    SPEAKING,
}

/**
 * Session and record are the only dialogue identities. A follow-up window is distinguished by
 * [followUpOriginRecordId]; there is no separate window counter.
 */
data class DialogueSnapshot(
    val state: DialogueState = DialogueState.DORMANT,
    val sessionId: String? = null,
    /** Only an active, still-adoptable record is current. */
    val recordId: String? = null,
    /** Record whose reply opened the current follow-up window without starting a new session. */
    val followUpOriginRecordId: String? = null,
    val doa: Int? = null,
)

/**
 * Pure interaction lifecycle. VAD only opens a capture; ASR or final semantic evidence admits a
 * record. Admission and input finalization are separate: a user may still be speaking after ASR
 * establishes the record. Arbitration decides who wins, never whether a record is still current.
 */
class DialogueStateMachine(
    private val sessionIdFactory: () -> String = { UUID.randomUUID().toString() },
) {
    private val _snapshot = MutableStateFlow(DialogueSnapshot())
    val snapshot: StateFlow<DialogueSnapshot> = _snapshot.asStateFlow()

    @Synchronized
    fun onWake(doa: Int? = null): DialogueSnapshot = update(
        DialogueSnapshot(
            state = DialogueState.LISTENING,
            sessionId = sessionIdFactory(),
            doa = doa,
        ),
    )

    /** An admitted record remains LISTENING until its entire input is finalized. */
    @Synchronized
    fun onSpeechCommitted(recordId: String, inputFinalized: Boolean = false): DialogueSnapshot {
        require(recordId.isNotBlank())
        val current = _snapshot.value
        // Only an explicit session entry point may leave DORMANT. Late recognition evidence
        // from a retired capture must never manufacture a new session after reset/expiry.
        if (current.state == DialogueState.DORMANT || current.sessionId == null) return current
        if (current.recordId == recordId) return current
        return update(current.copy(
            state = if (inputFinalized) DialogueState.PROCESSING else DialogueState.LISTENING,
            recordId = recordId,
            followUpOriginRecordId = null,
        ))
    }

    @Synchronized
    fun onInputFinalized(recordId: String): DialogueSnapshot = forRecord(recordId) {
        if (it.state == DialogueState.LISTENING) it.copy(state = DialogueState.PROCESSING) else it
    }

    @Synchronized
    fun onFinalSemantic(recordId: String): DialogueSnapshot = forRecord(recordId) {
        if (it.state == DialogueState.LISTENING || it.state == DialogueState.PROCESSING) {
            it.copy(state = DialogueState.RESPONDING)
        } else it
    }

    @Synchronized
    fun isCurrentRecord(recordId: String): Boolean =
        recordId.isNotBlank() && _snapshot.value.recordId == recordId

    @Synchronized
    fun onPlaybackStarted(recordId: String): DialogueSnapshot = forRecord(recordId) {
        if (it.state == DialogueState.RESPONDING) it.copy(state = DialogueState.SPEAKING) else it
    }

    /** Only a completed logical reply opens the next listening window. */
    @Synchronized
    fun onPlaybackEnded(recordId: String): DialogueSnapshot = forRecord(recordId) {
        if (it.state == DialogueState.SPEAKING || it.state == DialogueState.RESPONDING) {
            it.copy(
                state = DialogueState.LISTENING,
                recordId = null,
                followUpOriginRecordId = recordId,
            )
        } else it
    }

    @Synchronized
    fun onOutputSkipped(recordId: String): DialogueSnapshot = forRecord(recordId) {
        if (it.state == DialogueState.RESPONDING) {
            it.copy(
                state = DialogueState.LISTENING,
                recordId = null,
                followUpOriginRecordId = recordId,
            )
        } else it
    }

    @Synchronized
    fun onFollowUpExpired(sessionId: String): DialogueSnapshot {
        val current = _snapshot.value
        if (current.sessionId != sessionId || current.state != DialogueState.LISTENING ||
            current.recordId != null
        ) return current
        return update(DialogueSnapshot())
    }

    /** Processing expiry invalidates adoption; it never cancels the arbitration pipeline. */
    @Synchronized
    fun onThinkingExpired(recordId: String): DialogueSnapshot {
        val current = _snapshot.value
        if (current.recordId != recordId || current.state != DialogueState.PROCESSING) return current
        return update(DialogueSnapshot())
    }

    @Synchronized
    fun reset(): DialogueSnapshot = update(DialogueSnapshot())

    private fun forRecord(recordId: String, block: (DialogueSnapshot) -> DialogueSnapshot): DialogueSnapshot {
        val current = _snapshot.value
        if (recordId.isBlank() || current.recordId != recordId) return current
        return update(block(current))
    }

    private fun update(next: DialogueSnapshot): DialogueSnapshot {
        _snapshot.value = next
        return next
    }
}
