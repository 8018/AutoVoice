package com.autovoice.dm.dialog

import com.autovoice.business.api.DialogueTask
import com.autovoice.business.api.GuardRejection
import com.autovoice.business.api.GuardRejectionReason
import com.autovoice.business.api.TaskStatus

/**
 * Pure identity checks shared by session events, record-bound replies, playback callbacks and
 * task-bound actions. Rejections are values so callers can report them instead of silently
 * dropping an event.
 */
class IdentityGuard {
    fun checkSession(sessionId: String?, currentSessionId: String?): GuardRejection? {
        if (sessionId.isNullOrBlank() || sessionId != currentSessionId) {
            return GuardRejection(GuardRejectionReason.STALE_SESSION, sessionId, null)
        }
        return null
    }

    fun checkRecord(
        sessionId: String?,
        recordId: String?,
        currentSessionId: String?,
        currentRecordId: String?,
        pendingRecordId: String? = null,
    ): GuardRejection? {
        checkSession(sessionId, currentSessionId)?.let { return it }
        if (recordId.isNullOrBlank() || (recordId != currentRecordId && recordId != pendingRecordId)) {
            return GuardRejection(GuardRejectionReason.STALE_RECORD, sessionId, recordId)
        }
        return null
    }

    /** Playback callbacks belong to the record currently speaking/responding, never a new one. */
    fun checkPlayback(
        sessionId: String?,
        recordId: String?,
        currentSessionId: String?,
        currentRecordId: String?,
    ): GuardRejection? = checkRecord(sessionId, recordId, currentSessionId, currentRecordId)

    fun checkTask(
        sessionId: String?,
        originRecordId: String?,
        ver: Int?,
        currentSessionId: String?,
        active: DialogueTask<*>?,
        allowedStatus: Set<TaskStatus>? = null,
    ): GuardRejection? {
        checkSession(sessionId, currentSessionId)?.let { return it }
        if (active == null || active.key.sessionId != sessionId ||
            active.key.originRecordId != originRecordId || active.key.ver != ver
        ) {
            return GuardRejection(GuardRejectionReason.STALE_TASK_VER, sessionId, originRecordId, ver)
        }
        if (allowedStatus != null && active.status !in allowedStatus) {
            return GuardRejection(GuardRejectionReason.INVALID_TASK_STATE, sessionId, originRecordId, ver)
        }
        return null
    }
}
