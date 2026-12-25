package com.autovoice.app.navigation

import com.autovoice.business.api.AdoptedTurn
import com.autovoice.business.api.BusinessContextProvider
import com.autovoice.business.api.DomainSummary
import com.autovoice.voicebusiness.ContextCoordinator
import com.google.gson.Gson
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Synthetic input only. Timing is diagnostic because CI hosts have different scheduling jitter. */
class ContextBudgetTest {
    @Test fun frozenTurnBudgetAndProviderReads() {
        var reads = 0
        val coordinator = ContextCoordinator(listOf(
            BusinessContextProvider { turnId ->
                require(turnId.isNotEmpty())
                reads++
                DomainSummary("navigation", mapOf("status" to "ACTIVE", "waypointCount" to "3",
                    "expectation" to "CONFIRM_TRIP", "lastAction" to "已恢复加油站", "focusedStop" to "加油站"), true)
            },
            BusinessContextProvider { _ -> DomainSummary("climate", mapOf("power" to "on", "driverCelsius" to "22")) },
        ))
        listOf("再加个万达" to "先到万达，再到超市，再到加油站，再到家，确认修改吗？",
            "万达放到超市后面" to "先到超市，再到万达，再到加油站，再到家，确认修改吗？",
            "加油站也不要了" to "先到超市，再到万达，再到家，确认修改吗？").forEachIndexed { index, (user, reply) ->
            val turn = "history-$index"
            coordinator.capture(turn, user)
            coordinator.adopt(AdoptedTurn(turn, user))
            coordinator.reply(turn, reply)
        }
        repeat(500) { coordinator.freeze("warmup-$it") }
        val samples = LongArray(2_000) { index ->
            val turn = "measure-$index"
            val start = System.nanoTime()
            val snapshot = coordinator.freeze(turn)
            val elapsed = System.nanoTime() - start
            assertSame(snapshot, coordinator.freeze(turn))
            elapsed
        }
        assertEquals(2_503, reads)
        samples.sort()
        val id = "00000000-0000-0000-0000-000000000001"
        val gson = Gson()
        val idle = gson.toJson(ContextCoordinator(emptyList()).freeze(id)).toByteArray().size
        val example = gson.toJson(coordinator.freeze(id))
        val active = example.toByteArray().size
        assertTrue(idle <= 300)
        assertTrue(active <= 2048)
        println("context-budget idle=$idle active=$active p95-ns=${samples[1899]}")
        println("synthetic-turn=$example")
    }
}
