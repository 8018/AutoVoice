package com.autovoice.business.navigation

import com.autovoice.business.api.AdoptedTurn
import com.autovoice.navigation.*
import com.autovoice.voicecore.GatewayMessage
import com.google.gson.JsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class NavigationInputSessionTest {
    private var active: String? = null
    private var now = 0L
    private var shown: NavigationPanel? = null
    private val stops = mutableListOf<String>()
    private val choices = listOf("东站", "西站").mapIndexed { index, name ->
        Place("p$index", name, Point(31.2, 121.5, Crs.GCJ02), evidenceRef = "proof-$index")
    }
    private val session = NavigationInputSession(
        publish = { shown = it }, dispatch = { error("no start without confirmation") },
        activeTrip = { active }, now = { now }, stopNavigation = { stops += it; "stop" },
        savedPlace = { choices.first().copy(savedVersion = "1", evidenceRef = null) },
        render = { task ->
            val state = task.context
            NavigationPanel(task.key, "q-${task.key.ver}", "choose", choices.map { it.id to it.name },
                null, state.step, state.expectedStopId, false)
        },
        decode = { _, _ -> TripEvent.Offer(Trip(Purpose.NAVIGATE, listOf(Stop("s", "车站", choices)))) },
    )

    private fun say(text: String, propose: Boolean = false): String? {
        session.capture(text, text)
        return session.adopt(AdoptedTurn(text, text,
            proposal = if (propose) GatewayMessage("reply", JsonObject()) else null))
    }

    private fun pause() {
        say("导航到车站", true)
        session.presented(requireNotNull(shown))
        assertNull(say("天气怎么样"))
        assertNull(shown)
    }

    @Test fun pausedChoiceRequiresItsOriginalTripAndDeadline() {
        pause()
        active = "replacement"
        assertEquals("行程或选择已变化，请重新查询", say("刚才西站选第二个"))
        active = null
        now += 120_000
        assertEquals("行程或选择已变化，请重新查询", say("继续导航"))
        assertTrue(stops.isEmpty())
    }

    @Test fun pauseCanResumeByNameAndOrdinal() {
        pause()
        say("刚才西站选第二个")
        assertEquals("西站", session.current?.context?.trip?.stops?.single()?.selected?.name)
    }

    @Test fun shortcutUsesCapturedTripAndStaleStopCannotStopReplacement() {
        active = "old"
        say("去公司")
        assertEquals("old", session.current?.context?.replacing)
        assertEquals(Step.CONFIRM_TRIP, session.current?.context?.step)
        session.capture("stop", "结束导航")
        active = "new"
        assertEquals("导航行程已变更", session.adopt(AdoptedTurn("stop", "结束导航")))
        assertTrue(stops.isEmpty())
        say("取消")
        assertNull(session.current)
    }
}
