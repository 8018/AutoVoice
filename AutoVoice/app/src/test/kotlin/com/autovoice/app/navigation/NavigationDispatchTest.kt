package com.autovoice.app.navigation

import com.autovoice.business.api.AdoptedTurn
import com.autovoice.navigation.*
import com.autovoice.voicebusiness.navigation.*
import com.autovoice.voicebusiness.navigation.NavigationOperation as TripOperation
import com.autovoice.voicecore.GatewayMessage
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Exercise the actual adopted-input boundary, verification, planning, commit and physical dispatch adapter. */
class NavigationDispatchTest {
    private val operations = ArrayDeque<TripOperation>()
    private val samples = mutableListOf<NavigationOperationSample>()
    private val launches = mutableListOf<String>()
    private val queries = mutableListOf<Map<String, Any?>>()
    private var feedback = ""
    private var panel: NavigationPanel? = null
    private var active: String? = null
    private var review = "VALID"
    private var duringRead: () -> Unit = {}
    private var sdk = true
    private var paths = listOf("r1")
    private var proven = emptyMap<String, Set<Routing>>()
    private val controller = NavigationInputController(
        { panel = it }, operations::addLast, activeTrip = { active }, now = { 100L },
    )
    private val handler = NavigationDispatch(controller, { null }, { active }, { sdk }, { null },
        plan = { paths.map { MapRoute(it, 100, 20, 0.0, proven[it].orEmpty()) } },
        query = { args ->
            queries.add(args)
            duringRead()
            JsonParser.parseString("""{"status":"$review","evidenceRefs":["eB"]}""").asJsonObject
        }, effects = NavigationEffects({ id, route, plan, path, valid ->
            assertTrue(valid())
            launches.add(listOf(route.destination.name, plan, path).joinToString("/"))
            NavigationActionResult(id, NavigationActionStatus.STARTED, "started")
        }, { 100L }), feedback = { feedback = it }, now = { 100L },
        audit = NavigationOperationTracker({ 100L }, { { samples.add(it) } }),
    )

    private fun offer(hard: Boolean = false, purpose: String = "NAVIGATE") {
        val candidates = listOf("A", "B").joinToString(",") {
            """{"id":"$it","name":"地点$it","point":{"crs":"GCJ02","lat":2,"lon":3},"evidenceRef":"e$it"}"""
        }
        val payload = JsonParser.parseString("""{"segmentId":"seg","kind":"navigation","navigationProposal":{
          "turnId":"offer","base":null,"purpose":"$purpose","queryRef":"q","kind":"RESOLVED",
          "preferences":[],"requirements":${if (hard) """["AVOID_HIGHWAYS"]""" else "[]"},
          "stops":[{"stopId":"shop","candidates":[$candidates]}]}}""").asJsonObject
        controller.capture("offer")
        controller.adopt(AdoptedTurn("offer","导航到地点",proposal = GatewayMessage("reply",payload)))
        controller.presented(requireNotNull(panel))
    }

    private fun answer(text: String) {
        controller.capture("turn-$text")
        controller.adopt(AdoptedTurn("turn-$text",text))
        panel?.let(controller::presented)
    }

    private fun runEffects() = runBlocking {
        while (operations.isNotEmpty()) handler.dispatch(operations.removeFirst())
        panel?.let(controller::presented)
    }

    @Test fun evidenceFailureCountsOneRequestWithNoAuthorization() {
        review = "EXPIRED"
        offer()
        answer("第二个")
        runEffects()
        assertEquals("TRIP_REQUEST", samples.single().operation.name)
        assertEquals(NavigationOutcome.REJECTED, samples.single().outcome)
        assertTrue(launches.isEmpty())
    }

    @Test fun voiceTextAndTapRevalidateTheSameBAndDispatchOneVerifiedSdkPath() {
        for (source in listOf("voice", "text", "tap")) {
            offer()
            when (source) {
                "voice" -> answer("第二个")
                "text" -> {
                    controller.capture("text", "第二个")
                    controller.adopt(AdoptedTurn("text","第一个"))
                }
                else -> controller.click(panel!!,"B")
            }
            val operation = operations.first()
            runEffects()
            assertEquals(listOf("B"), queries.single()["candidateIds"])
            assertEquals(listOf("eB"), queries.single()["evidenceRefs"])
            assertEquals("REVALIDATE",queries.single()["action"])
            assertTrue(launches.single().startsWith("地点B/"))
            assertTrue(launches.single().endsWith("/r1"))
            assertNull(controller.current)
            runBlocking { handler.dispatch(operation) }
            assertEquals(1, launches.size)
            launches.clear()
            queries.clear()
        }
    }

    @Test fun changingTheActivePathOrCancellingDuringRecheckInvalidatesTheResult() {
        offer()
        answer("第二个")
        duringRead = { active = "other-route" }
        runEffects()
        assertTrue(launches.isEmpty())
        controller.reset()
        active = null
        offer()
        answer("第二个")
        duringRead = { answer("取消") }
        runEffects()
        assertNull(controller.current)
        assertTrue(launches.isEmpty())
    }

    @Test fun missingProviderOrUnsupportedHardConstraintNeverFallsBackToAnOrdinaryUri() {
        for (result in listOf("UNAVAILABLE","CHANGED","EXPIRED")) {
            controller.reset()
            review = result
            sdk = false
            offer()
            answer("第二个")
            runEffects()
            assertTrue(launches.isEmpty())
            assertEquals(Step.BLOCKED, controller.current!!.context.step)
        }
        controller.reset()
        sdk = true
        review = "VALID"
        offer(hard = true)
        answer("第二个")
        runEffects()
        assertTrue(launches.isEmpty())
        assertTrue(feedback.contains("高速"))
    }

    @Test fun matchingIdsCannotPromotePreparationToAnUnverifiedUriLaunch() {
        sdk = false
        offer()
        answer("第二个")
        val pending = operations.first()
        assertTrue(pending.effect is TripEffect.Prepare)
        val forged = pending.copy(effect = TripEffect.Start(pending.effect.operationId))
        runBlocking { handler.dispatch(forged) }
        assertTrue(launches.isEmpty())
        assertNull(controller.contextFor(forged))
        runEffects()
        assertEquals("REVALIDATE", queries.single()["action"])
        assertEquals(1, launches.size)
    }

    @Test fun reconnectDropsInFlightReviewAndAlreadyQueuedAuthorization() {
        offer()
        answer("第二个")
        duringRead = controller::connectionLost
        runEffects()
        assertNull(controller.current)
        assertTrue(launches.isEmpty())

        duringRead = {}
        offer()
        answer("第二个")
        runBlocking { handler.dispatch(operations.removeFirst()) }
        val queued = operations.first()
        assertTrue(queued.effect is TripEffect.Start)
        controller.connectionLost()
        assertNull(controller.contextFor(queued))
        runEffects()
        assertTrue(launches.isEmpty())
        assertNull(controller.current)
    }

    @Test fun onlyLocalProofBoundToTheSelectedPathCanSatisfyAHardRequirement() {
        paths = listOf("r1", "r2")
        proven = mapOf("r2" to setOf(Routing.AVOID_HIGHWAYS))
        offer(hard = true)
        answer("第二个")
        runEffects()
        assertTrue(launches.single().endsWith("/r2"))
    }

    @Test fun previewAndRouteChoiceAreReadOnlyUntilAnExplicitCommand() {
        paths = listOf("r1","r2")
        offer(purpose = "PREVIEW")
        answer("第二个")
        answer("确认预览")
        runEffects()
        answer("第二条")
        assertTrue(launches.isEmpty())
        answer("开始导航")
        runEffects()
        assertTrue(launches.single().endsWith("/r2"))
    }
}
