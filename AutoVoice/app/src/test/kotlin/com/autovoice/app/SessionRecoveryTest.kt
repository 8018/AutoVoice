package com.autovoice.app

import com.autovoice.common.SessionRecovery
import com.google.gson.Gson
import com.google.gson.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SessionRecoveryTest {

    private fun payload(json: String): JsonObject = Gson().fromJson(json, JsonObject::class.java)

    @Test
    fun `reports recovery metadata independently of local navigation task state`() {
        for (state in listOf("new", "resumed", "reset")) {
            for (valid in listOf(false, true)) {
                val ready = payload("""{"sessionState":"$state","navigationCandidatesValid":$valid}""")
                assertEquals(SessionRecovery(state, valid), SessionRecovery.parse(ready))
            }
        }
    }

    @Test
    fun `legacy server without recovery fields defaults to new and false`() {
        assertEquals(SessionRecovery("new", false), SessionRecovery.parse(payload("""{"sessionId":"s1"}""")))
    }
}
