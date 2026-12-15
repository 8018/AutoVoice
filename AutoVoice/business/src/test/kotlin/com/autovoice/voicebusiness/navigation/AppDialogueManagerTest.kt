package com.autovoice.voicebusiness.navigation

import com.autovoice.business.DefaultBusinessHandler
import com.autovoice.business.vehicle.MockVehicleState
import com.autovoice.business.OperationId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AppDialogueManagerTest {
    @Test fun previewSelectionKeepsPreferenceAndCannotStartGuidance() {
        val requests = mutableListOf<RoutePreference?>()
        val manager = AppDialogueManager({ "interaction" }, {}, { error("unexpected URI") },
            mapRequest = { _, id, _, preference ->
                requests.add(preference)
                NavigationActionResult(id, NavigationActionStatus.PENDING, "查询中")
            })
        manager.bindUiActions(DefaultBusinessHandler(MockVehicleState(), manager.navigationExecutor)) { _, _ -> }
        val candidate = NavigationExecutor.NavigationCandidate("机场", 30.0, 104.0, candidateId = "a")
        manager.navigationSession.offer(listOf(candidate), "choices", "turn", true, RoutePreference.LESS_TOLLS)
        val shown = manager.navigationSession.snapshot
        manager.selectCandidate(shown, candidate)
        manager.selectCandidate(shown, candidate)
        assertEquals(listOf(RoutePreference.LESS_TOLLS), requests)
        assertEquals(NavigationHandoff.NONE, manager.navigationSession.snapshot.handoff)
    }

    @Test
    fun `only a dismissal of the displayed list closes its owning follow up once`() {
        val closed = mutableListOf<Pair<String, String>>()
        val opened = mutableListOf<String>()
        val manager = AppDialogueManager({ "interaction" }, {}, { opened.add(it) })
        manager.bindUiActions(DefaultBusinessHandler(MockVehicleState(), manager.navigationExecutor)) { interactionId, turnId ->
            closed.add(interactionId to turnId)
        }
        val candidate = NavigationExecutor.NavigationCandidate("机场", 30.0, 104.0, candidateId = "a")
        manager.navigationSession.offer(listOf(candidate), "same", "old")
        val old = manager.navigationSession.snapshot
        manager.navigationSession.offer(listOf(candidate), "same", "new")
        val current = manager.navigationSession.snapshot

        manager.dismissCandidates(old)
        manager.selectCandidate(old, candidate)
        manager.onInteractionExpired("old")
        assertTrue(closed.isEmpty())
        assertTrue(opened.isEmpty())
        assertEquals(current, manager.navigationSession.snapshot)
        manager.dismissCandidates(current)
        manager.dismissCandidates(current)
        assertEquals(listOf("interaction" to "new"), closed)
    }

    @Test
    fun `missing context and transport recovery invalidate only pending selections`() {
        val replies = mutableListOf<String>()
        val manager = AppDialogueManager({ it }, {}, { true }, onReplyText = replies::add)
        val candidate = NavigationExecutor.NavigationCandidate("机场", 30.0, 104.0, candidateId = "a")
        manager.navigationSession.offer(listOf(candidate), "s", "one")
        val old = requireNotNull(manager.navigationContext())
        manager.onTransportDisconnected()
        assertEquals(null, manager.navigationContext())
        manager.navigationSession.offer(listOf(candidate), "s", "two")
        manager.onContextMissing(old)
        assertTrue(replies.isEmpty())
        val current = requireNotNull(manager.navigationContext())
        manager.onContextMissing(current)
        manager.onContextMissing(current)
        assertEquals(listOf("地点选择已失效，请重新搜索"), replies)
        manager.navigationSession.offer(listOf(candidate), "s", "three")
        manager.onTransportReady()
        assertEquals(null, manager.navigationContext())
    }

    @Test
    fun `UI commands capture the offered task and cannot act on its replacement`() {
        val manager = AppDialogueManager({ "interaction" }, {}, { true })
        val candidate = NavigationExecutor.NavigationCandidate("机场", 30.0, 104.0, candidateId = "a")
        manager.navigationSession.offer(listOf(candidate), "first", "turn-1")
        val select = requireNotNull(manager.selectionCommand(manager.navigationSession.snapshot, candidate))
        val cancel = requireNotNull(manager.dismissalCommand(manager.navigationSession.snapshot))
        assertEquals(OperationId.NAVIGATION_SELECT, select.operationId)
        assertEquals(OperationId.NAVIGATION_CANCEL, cancel.operationId)
        assertFalse(select.turnId == cancel.turnId)

        manager.navigationSession.offer(listOf(candidate), "replacement", "turn-2")
        assertFalse(manager.navigationExecutor.execute(select.intent, select.turnId))
        assertFalse(manager.navigationExecutor.execute(cancel.intent, cancel.turnId))
        val currentCancel = requireNotNull(manager.dismissalCommand(manager.navigationSession.snapshot))
        assertTrue(manager.navigationExecutor.execute(currentCancel.intent, currentCancel.turnId))
        assertEquals(null, manager.dismissalCommand(manager.navigationSession.snapshot))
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
        assertEquals(null, manager.selectionCommand(manager.navigationSession.snapshot, candidate))
        val cancel = requireNotNull(manager.dismissalCommand(manager.navigationSession.snapshot))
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
