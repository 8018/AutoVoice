package com.autovoice.app.navigation

import com.autovoice.business.api.AdoptedTurn
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.SlotValue
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/** Replay the normalized server slots without starting an activity or using a network. */
class NavigationBaselineTest {
    @TestFactory
    fun legacyTurns(): List<DynamicTest> {
        val rows = JSONArray(requireNotNull(javaClass.getResourceAsStream("/navigation/baseline.json"))
            .bufferedReader().use { it.readText() })
        assertEquals(6, rows.length())
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            DynamicTest.dynamicTest(row.getString("caseId")) {
                val input = NavigationInputController({}, { error("Legacy action must not dispatch") })
                val turns = listOfNotNull(row, row.optJSONObject("followUp"))
                for (turn in turns) {
                    val expected = turn.getJSONObject("legacy")
                    val action = expected.getString("intent")
                    val id = turn.getString("caseId")
                    if (action != "text") {
                        val slots = expected.getJSONObject("slots")
                        val intent = Intent(
                            schemaVersion = "1.0", domain = "navigation", intent = action,
                            confidence = 1.0, source = expected.getString("source"),
                            slots = slots.keys().asSequence().associateWith { key ->
                                when (val value = slots.get(key)) {
                                    is Number -> SlotValue.Number(value.toDouble())
                                    is String, is JSONArray -> SlotValue.StringValue(value.toString())
                                    else -> error("Unexpected navigation slot $key")
                                }
                            },
                        )
                        input.capture(id)
                        input.adopt(AdoptedTurn(id, "", intent))
                        assertEquals(null, input.current)
                    }
                }
            }
        }
    }
}
