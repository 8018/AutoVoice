package com.autovoice.business
import com.autovoice.business.api.*

import com.autovoice.business.vehicle.MockVehicleState
import com.autovoice.voicecore.Intent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DefaultBusinessHandlerTest {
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
