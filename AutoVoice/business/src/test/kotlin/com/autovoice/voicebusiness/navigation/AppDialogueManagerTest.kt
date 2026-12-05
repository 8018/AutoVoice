package com.autovoice.voicebusiness.navigation

import com.autovoice.business.OperationId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AppDialogueManagerTest {
    @Test
    fun `UI commands capture the offered task and cannot act on its replacement`() {
        val manager = AppDialogueManager({ "interaction" }, {}, { true })
        val candidate = NavigationExecutor.NavigationCandidate("机场", 30.0, 104.0, candidateId = "a")
        manager.navigationSession.offer(listOf(candidate), "first", "turn-1")
        val select = requireNotNull(manager.selectionCommand(candidate))
        val cancel = requireNotNull(manager.dismissalCommand())
        assertEquals(OperationId.NAVIGATION_SELECT, select.operationId)
        assertEquals(OperationId.NAVIGATION_CANCEL, cancel.operationId)
        assertFalse(select.turnId == cancel.turnId)

        manager.navigationSession.offer(listOf(candidate), "replacement", "turn-2")
        assertFalse(manager.navigationExecutor.execute(select.intent, select.turnId))
        assertFalse(manager.navigationExecutor.execute(cancel.intent, cancel.turnId))
        val currentCancel = requireNotNull(manager.dismissalCommand())
        assertTrue(manager.navigationExecutor.execute(currentCancel.intent, currentCancel.turnId))
        assertEquals(null, manager.dismissalCommand())
    }

    @Test
    fun `chat domain changes once and rejected capture change does not publish mode`() {
        val applied = mutableListOf<Boolean>()
        var allow = false
        val manager = AppDialogueManager({ "interaction" }, {}, { true }) { enabled ->
            applied += enabled
            allow
        }
        assertFalse(manager.setChatMode(true))
        assertFalse(manager.isChatMode)
        allow = true
        assertTrue(manager.setChatMode(true))
        assertTrue(manager.isChatMode)
        assertFalse(manager.setChatMode(true))
        assertTrue(manager.setChatMode(false))
        assertFalse(manager.isChatMode)
        assertEquals(listOf(true, true, false), applied)
    }

    @Test
    fun `legacy candidate lists without selection identity support dismissal`() {
        val manager = AppDialogueManager({ "interaction" }, {}, { true })
        val candidate = NavigationExecutor.NavigationCandidate("机场", 30.0, 104.0)
        manager.navigationSession.offer(listOf(candidate), originTurnId = "legacy")
        assertEquals(null, manager.selectionCommand(candidate))
        val cancel = requireNotNull(manager.dismissalCommand())
        assertTrue(manager.navigationExecutor.execute(cancel.intent, cancel.turnId))
        assertTrue(manager.navigationSession.snapshot.candidates.isEmpty())
    }

    @Test
    fun `publishes and revokes the exact navigation context when the dialogue ends`() {
        val contexts = mutableListOf<NavigationTaskContextRef>()
        val manager = AppDialogueManager({ "interaction" }, {}, { true })
        manager.bindNavigationContextSender(contexts::add)
        manager.navigationSession.offer(
            listOf(NavigationExecutor.NavigationCandidate("机场", 30.0, 104.0, candidateId = "a")),
            selectionId = "selection",
            originTurnId = "turn",
        )
        assertEquals(1, contexts.size)
        manager.onInteractionChanged(null)
        assertEquals(2, contexts.size)
        assertEquals(contexts.first().copy(active = false), contexts.last())
    }
}
