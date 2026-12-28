package com.autovoice.business
import com.autovoice.business.adapters.ConversationDomainAdapter
import com.autovoice.business.api.*
import com.autovoice.business.execution.ActionExecutor
import com.autovoice.business.execution.ActionOutcome

import com.autovoice.business.vehicle.MockVehicleState
import com.autovoice.voicecore.Intent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DefaultBusinessHandlerTest {
    @Test fun adapterUsesOnlyTheInjectedExecutorAndHonoursItsOutcome() {
        val calls = mutableListOf<String>()
        val changes = mutableListOf<Boolean>()
        val command = BusinessCommand("turn", Intent(
            "1.0", "conversation", "enter_chat", emptyMap(), 1.0, "rule.nlu",
        ))
        val outcomes = listOf(
            ActionOutcome.APPLIED to BusinessResult.Status.APPLIED,
            ActionOutcome.DUPLICATE to BusinessResult.Status.DUPLICATE,
            ActionOutcome.FAILED to BusinessResult.Status.FAILED,
            ActionOutcome.INVALID_TURN to BusinessResult.Status.REJECTED,
        )
        for ((outcome, status) in outcomes) {
            val executor = ActionExecutor { id, action ->
                calls += id
                if (outcome == ActionOutcome.APPLIED) check(action())
                outcome
            }
            val adapter = ConversationDomainAdapter(executor, changes::add)
            assertEquals(status, adapter.execute(command).status)
        }
        assertEquals(List(4) { "turn" }, calls)
        assertEquals(listOf(true), changes)
    }

    @Test fun differentDomainsShareOneClaim() {
        val gateway = ActionExecutionGateway()
        val handler = DefaultBusinessHandler(MockVehicleState(), actionGateway = gateway)
        val conversation = Intent("1.0", "conversation", "enter_chat", emptyMap(), 1.0, "rule.nlu")
        val news = conversation.copy(domain = "news", intent = "read_briefing")
        assertEquals(BusinessResult.Status.APPLIED, handler.handle(BusinessCommand("same", conversation)).status)
        assertEquals(true, gateway.hasClaimed("same"))
        assertEquals(BusinessResult.Status.DUPLICATE, handler.handle(BusinessCommand("same", news)).status)
    }

    @Test fun `travel business marker starts generation once after business adoption`() {
        val started = mutableListOf<String>()
        val handler = DefaultBusinessHandler(
            vehicle = MockVehicleState(),
            onTravelGuideStarted = started::add,
        )
        val marker = BusinessCommand("travel-turn", Intent(
            schemaVersion = "1.0", domain = "travel", intent = "plan_guide",
            slots = emptyMap(), confidence = 1.0, source = "llm.plan_travel",
        ))
        val first = handler.handle(marker)
        assertEquals(BusinessResult.Status.APPLIED, first.status)
        assertEquals(BusinessResult.Continuation.EXTERNAL_STREAM, first.continuation)
        assertEquals(BusinessResult.Status.DUPLICATE, handler.handle(marker).status)
        assertEquals(listOf("travel-turn"), started)
    }

    @Test fun `exit dialogue leaves chat and invokes local lifecycle exit without speech`() {
        val modes = mutableListOf<Boolean>()
        var exits = 0
        val handler = DefaultBusinessHandler(
            vehicle = MockVehicleState(),
            onConversationMode = modes::add,
            onExitDialogue = { exits++ },
        )
        val command = BusinessCommand("turn", Intent(
            schemaVersion = "1.0", domain = "conversation", intent = "exit_dialogue",
            slots = emptyMap(), confidence = 1.0, source = "rule.nlu",
        ))
        assertEquals(BusinessResult.Status.REJECTED, handler.handle(command.copy(recordId = "")).status)
        val result = handler.handle(command)
        assertEquals(BusinessResult.Status.DUPLICATE, handler.handle(command).status)

        assertEquals(BusinessResult.Status.APPLIED, result.status)
        assertEquals(null, result.speakText)
        assertEquals(listOf(false), modes)
        assertEquals(1, exits)
    }
}
