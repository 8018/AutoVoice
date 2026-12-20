package com.autovoice.voicecore

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DevicePriorityTest {
    // Independent of the catalog and generator. Cross every name with every domain.
    private val commands = mapOf(
        "climate" to listOf("apply", "power_on", "power_off", "set_temperature"),
        "window" to listOf("power_on", "power_off"),
        "conversation" to listOf("enter_chat", "exit_chat", "exit_dialogue"),
        "news" to listOf("read_briefing"),
        "travel" to listOf("plan_guide"),
        "navigation" to listOf("stop_navigation", "navigate"),
    )

    @Test
    fun priorityAndCandidateTruthTable() {
        assertEquals(13, commands.values.sumOf { it.size })
        val names = commands.values.flatten().toSet() + listOf("unlisted", "unknown")
        val populated = mapOf("temperature" to SlotValue.Number(24.0))
        for (domain in commands.keys + "unlisted") {
            for (name in names) {
                for (slots in listOf(emptyMap(), populated)) {
                    val input = Intent("1.0", domain, name, slots, 1.0, "rule.nlu")
                    val id = "$domain.$name"
                    val case = "$id slots=$slots"
                    val window = id == "window.power_on" || id == "window.power_off"
                    val exit = id == "conversation.exit_dialogue"
                    val stop = id == "navigation.stop_navigation"
                    val immediate = window || exit || stop
                    assertEquals(window, input.isWindowPower(), "isWindowPower $case")
                    assertEquals(exit, input.isDialogueExit(), "isDialogueExit $case")
                    assertEquals(stop, input.isNavigationStop(), "isNavigationStop $case")
                    assertEquals(immediate, input.isImmediateLocalCommand(), "priority $case")

                    val result = DeviceCandidate.from("turn", input).result
                    when {
                        name == "unknown" -> assertEquals(DeviceCandidate.Miss, result, case)
                        !immediate -> assertEquals("unsupported", (result as? DeviceCandidate.Error)?.code, case)
                        slots.isNotEmpty() -> assertEquals("invalid_result", (result as? DeviceCandidate.Error)?.code, case)
                        else -> assertEquals(input, (result as? DeviceCandidate.Action)?.intent, case)
                    }
                }
            }
        }
    }
}
