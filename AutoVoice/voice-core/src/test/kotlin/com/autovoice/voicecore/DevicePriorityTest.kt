package com.autovoice.voicecore

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DevicePriorityTest {
    @Test
    fun exactStopVocabularyAndInvalidCandidates() {
        assertEquals(setOf("退出导航", "停止导航", "关闭导航", "结束导航"), DeviceCommand.STOP_NAVIGATION_COMMANDS)
        val action = Intent("1.0", "window", "power_off", emptyMap(), 1.0, "rule.nlu")
        for (bad in listOf(action.copy(schemaVersion = "2.0"), action.copy(confidence = Double.NaN),
                action.copy(confidence = -0.1), action.copy(confidence = 1.1))) {
            assertEquals("invalid_result", (DeviceCandidate.from("turn", bad).result as DeviceCandidate.Error).code)
        }
    }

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
                    assertEquals(id == "window.power_on", DeviceCommand.WINDOW_POWER_ON.matches(input), case)
                    assertEquals(id == "window.power_off", DeviceCommand.WINDOW_POWER_OFF.matches(input), case)
                    assertEquals(exit, DeviceCommand.CONVERSATION_EXIT_DIALOGUE.matches(input), "isDialogueExit $case")
                    assertEquals(stop, DeviceCommand.NAVIGATION_STOP_NAVIGATION.matches(input), "isNavigationStop $case")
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
