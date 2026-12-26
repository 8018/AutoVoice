package com.autovoice.app.navigation

import com.autovoice.business.api.TaskKey
import com.autovoice.business.navigation.EditEvidence
import com.autovoice.navigation.*
import com.autovoice.protocol.navigation.NavigationWire
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class NavigationEvidenceAdapterTest {
    @Test fun revalidationIsBoundToTheExactTaskAndStopAndFailsClosed() = runBlocking {
        val task = TaskKey("session", "origin", 3)
        val evidence = EditEvidence("query", "stop", Place("candidate", "学校",
            Point(30.0, 110.0, Crs.GCJ02), evidenceRef = "proof"))
        val ids = mutableSetOf<String>()
        var reply: JsonObject? = null
        val port = NavigationEvidenceAdapter { request ->
            assertEquals("REVALIDATE", request["action"])
            assertEquals("query", request["queryRef"])
            assertEquals(listOf("stop"), request["stopIds"])
            assertEquals(listOf("candidate"), request["candidateIds"])
            assertEquals(listOf("proof"), request["evidenceRefs"])
            val id = request["operationId"] as String
            assertTrue(ids.add(id))
            assertEquals(NavigationWire.Reference(id, task.base(), "edit-3"), request["navigationContext"])
            reply
        }
        assertFalse(port.valid(task, evidence))
        reply = JsonObject().apply { add("status", JsonObject()) }
        assertFalse(port.valid(task, evidence))
        reply = JsonObject().apply { addProperty("status", "VALID") }
        assertFalse(port.valid(task, evidence))
        reply!!.add("evidenceRefs", com.google.gson.JsonArray().apply { add("other") })
        assertFalse(port.valid(task, evidence))
        reply!!.add("evidenceRefs", com.google.gson.JsonArray().apply { add("proof") })
        assertTrue(port.valid(task, evidence))
    }

    @Test fun orderedReferencesAreRequiredForRepeatedStops() = runBlocking {
        val context = NavigationWire.Reference("op", TaskKey("session", "origin", 2).base(), "expect-2")
        val selections = listOf(SelectionRef("a", "same", "1"), SelectionRef("b", "same", "2"))
        var response = JsonObject()
        val port = NavigationEvidenceAdapter { fields ->
            assertEquals(listOf("a", "b"), fields["stopIds"])
            assertEquals(listOf("same", "same"), fields["candidateIds"])
            assertEquals(listOf("1", "2"), fields["evidenceRefs"])
            assertEquals(context, fields["navigationContext"])
            response
        }
        for (values in listOf("[1,2]", """["2","1"]""", """["1"]""", "null", "{}")) {
            response = com.google.gson.JsonParser.parseString(
                """{"status":"VALID","evidenceRefs":$values}"""
            ).asJsonObject
            assertNull(port.verify(context, "query", selections))
        }
        response = com.google.gson.JsonParser.parseString("""{"status":"EXPIRED","evidenceRefs":["1","2"]}""").asJsonObject
        assertNull(port.verify(context, "query", selections))
        response.addProperty("status", "VALID")
        assertEquals(listOf("1", "2"), port.verify(context, "query", selections))
    }
}
