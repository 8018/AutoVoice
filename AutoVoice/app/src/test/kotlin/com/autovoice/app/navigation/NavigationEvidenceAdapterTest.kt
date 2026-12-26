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
        assertTrue(port.valid(task, evidence))
    }
}
