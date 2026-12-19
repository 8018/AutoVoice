package com.autovoice.voicebusiness

import java.io.File
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Machine-checkable architectural constraints for the DM kernel. */
class DmArchitectureTest {
    private fun sources() = File("src/main/kotlin").walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .map { it to it.readText().lowercase() }
        .toList()

    @Test
    fun `AC-ARCH-3 DM contains no domain branches or domain state`() {
        val banned = listOf("navigation", "news", "climate", "travel", "awaitingnews", "newswaiting")
        for ((file, text) in sources()) {
            for (term in banned) {
                assertFalse(text.contains(term), "${file.name} contains domain term $term")
            }
        }
    }

    @Test
    fun `AC-ARCH-4 dialogue snapshot and task coordinator retain only session record ver`() {
        val files = listOf(
            "src/main/kotlin/com/autovoice/voicebusiness/dialog/DialogueStateMachine.kt",
            "src/main/kotlin/com/autovoice/voicebusiness/dialog/TaskCoordinator.kt",
            "src/main/kotlin/com/autovoice/voicebusiness/dialog/TurnAdmissionGate.kt",
            "../business/api/src/main/kotlin/com/autovoice/business/TaskCoordinator.kt",
            "../business/api/src/main/kotlin/com/autovoice/business/TaskContracts.kt",
        )
        val aliases = listOf("interactionid", "turnid", "listenwindowgeneration", "taskid", "planid", "effectid")
        for (name in files) {
            val file = File(name)
            assertTrue(file.isFile, "task identity source $name missing")
            val text = file.readText().lowercase()
            for (alias in aliases) {
                assertFalse(text.contains(alias), "$name contains legacy alias $alias")
            }
        }
    }
}
