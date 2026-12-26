package com.autovoice.app

import com.autovoice.app.navigation.NavigationDispatch
import com.autovoice.app.navigation.NavigationInputController
import com.autovoice.voicebusiness.navigation.NavigationPanel
import com.autovoice.business.api.AdoptedTurn
import com.autovoice.voicebusiness.navigation.*
import com.autovoice.voicecore.GatewayMessage
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

private val airports by lazy {
    requireNotNull(AirportSelectionTest::class.java.getResourceAsStream("/navigation-selection-scenario.json"))
        .bufferedReader().use { JsonParser.parseReader(it).asJsonObject }
}

internal fun airportOffer(): AdoptedTurn {
    val choices = airports["candidates"].asJsonArray.joinToString(",") { value ->
        val candidate = value.asJsonObject
        val id = candidate["candidateId"].asString
        """{"id":"$id","name":${candidate["poiname"]},"evidenceRef":"ev-$id",
          "point":{"crs":"GCJ02","lat":${candidate["lat"]},"lon":${candidate["lon"]}}}"""
    }
    val payload = JsonParser.parseString("""{"segmentId":"seg","kind":"navigation","navigationProposal":{
        "turnId":"offer","base":null,"purpose":"NAVIGATE","queryRef":"airport","kind":"RESOLVED",
        "preferences":[],"requirements":[],"stops":[{"stopId":"dest","candidates":[$choices]}]}}""").asJsonObject
    return AdoptedTurn("offer", "导航到机场", proposal = GatewayMessage("reply", payload))
}

class AirportSelectionTest {
    private val operations = ArrayDeque<NavigationOperation>()
    private var panel: NavigationPanel? = null
    private var now = 100L
    private val input = NavigationInputController({ panel = it }, operations::addLast, now = { now })

    private fun offer(): NavigationPanel {
        input.capture("offer")
        input.adopt(airportOffer())
        assertTrue(operations.isEmpty())
        return requireNotNull(panel).also(input::presented)
    }

    @Test fun selectedAirportIsRevalidatedBeforeOneExactUriHandoff() = runBlocking {
        val shown = offer()
        val expected = airports["expectedCandidateId"].asString
        input.capture("choice")
        input.adopt(AdoptedTurn("choice", airports["answers"].asJsonArray.first().asString))
        val uris = mutableListOf<String>()
        val dispatch = NavigationDispatch(input, { null }, { null }, { false }, { null },
            plan = { error("URI handoff must not start the SDK") },
            query = { request ->
                assertEquals(listOf(expected), request["candidateIds"])
                JsonParser.parseString("""{"status":"VALID","evidenceRefs":["ev-$expected"]}""").asJsonObject
            },
            effects = NavigationEffects({ id, trip, _, _, valid ->
                assertTrue(valid())
                uris += NavigationHandoff.handoffUri(trip)
                NavigationActionResult(id, NavigationActionStatus.HANDED_OFF, "已交接")
            }, { now }),
            feedback = {}, now = { now })
        val prepare = operations.removeFirst()
        dispatch.dispatch(prepare)
        assertTrue(uris.isEmpty())
        val start = operations.removeFirst()
        dispatch.dispatch(start)
        dispatch.dispatch(start)
        input.click(shown, expected)
        assertEquals(listOf(airports["expectedUri"].asString), uris)
        assertNull(input.current)
        assertTrue(operations.isEmpty())
    }

    @Test fun expiredOrReplacedOptionsCannotSelectAnotherAirport() {
        val shown = offer()
        now += 120_000L
        input.click(shown, shown.options.first().first)
        assertTrue(operations.isEmpty())
        input.reset()
        val replacement = offer()
        input.click(shown, shown.options.last().first)
        assertSame(replacement, panel)
        assertTrue(operations.isEmpty())
    }
}
