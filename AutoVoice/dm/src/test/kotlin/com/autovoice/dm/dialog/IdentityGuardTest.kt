package com.autovoice.dm.dialog

import com.autovoice.business.api.DialogueTask
import com.autovoice.business.api.GuardRejectionReason
import com.autovoice.business.api.InputExpectation
import com.autovoice.business.api.TaskKey
import com.autovoice.business.api.TaskStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class IdentityGuardTest {
    private val guard = IdentityGuard()
    private val key = TaskKey("session-1", "record-1", 3)
    private val task = DialogueTask(key, "navigation", TaskStatus.WAITING_INPUT,
        InputExpectation("choice", 30_000), "context")

    @Test fun `session is checked before record and task state`() {
        assertEquals(GuardRejectionReason.STALE_SESSION,
            guard.checkSession("old-session", "session-1")?.reason)
        assertEquals(GuardRejectionReason.STALE_SESSION,
            guard.checkRecord("old-session", "old-record", "session-1", "record-1")?.reason)
        assertEquals(GuardRejectionReason.STALE_SESSION,
            guard.checkTask("old-session", "record-1", 3, "session-1", task)?.reason)
        assertNull(guard.checkSession("session-1", "session-1"))
    }

    @Test fun `record accepts the current or pending record and rejects older ones`() {
        assertNull(guard.checkRecord("session-1", "record-2", "session-1", "record-1", "record-2"))
        val rejection = guard.checkRecord("session-1", "record-0", "session-1", "record-1", "record-2")!!
        assertEquals(GuardRejectionReason.STALE_RECORD, rejection.reason)
        assertEquals("session-1", rejection.sessionId)
        assertEquals("record-0", rejection.recordId)
        assertEquals(GuardRejectionReason.STALE_RECORD,
            guard.checkPlayback("session-1", "record-0", "session-1", "record-1")?.reason)
    }

    @Test fun `task guard reports stale version separately from invalid state`() {
        assertNull(guard.checkTask("session-1", "record-1", 3, "session-1", task))
        assertEquals(GuardRejectionReason.STALE_TASK_VER,
            guard.checkTask("session-1", "record-1", 2, "session-1", task)?.reason)
        assertEquals(GuardRejectionReason.STALE_TASK_VER,
            guard.checkTask("session-1", "record-other", 3, "session-1", task)?.reason)
        assertEquals(GuardRejectionReason.STALE_TASK_VER,
            guard.checkTask("session-1", "record-1", 3, "session-1", null)?.reason)
        assertEquals(GuardRejectionReason.INVALID_TASK_STATE,
            guard.checkTask("session-1", "record-1", 3, "session-1", task,
                setOf(TaskStatus.EXECUTING))?.reason)
    }
}
