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
    private var delayMs = 0L
    private var onTimeout: (() -> Unit)? = null
    private var shown: NavigationPanel? = null
    private val stops = mutableListOf<String>()
    private val choices = listOf("东站", "西站").mapIndexed { index, name ->
        Place("p$index", name, Point(31.2, 121.5, Crs.GCJ02), evidenceRef = "proof-$index")
    }
    private val session = NavigationInputSession(
        localPorts = { com.autovoice.business.api.TaskPortFactory { FakeTaskPort() } },
        schedule = { delay, callback -> delayMs = delay; onTimeout = callback; null },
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

    @Test fun pendingTaskBlocksBothMapEditorsButForgettingOnlyClearsTheDisplayedRecord() {
        say("导航到车站", true)
        val task = requireNotNull(session.current)
        val shown = NavigationMapState(externalKey = "old")
        for (action in listOf(ExternalRouteAction.ADD, ExternalRouteAction.DELETE)) {
            assertTrue(session.editExternalRoute(shown, action) { error("unexpected forget") }.contains("任务"))
        }
        assertTrue(session.editRoute(shown, shown, null)!!.contains("任务"))
        assertEquals("old", session.editExternalRoute(shown, ExternalRouteAction.FORGET) { it })
        assertSame(task, session.current)
    }

    @Test fun embeddedDeleteRequiresTheSameLiveRouteAndRendersFreshOptions() {
        val id = MapTripIdentity("trip", 1, "path")
        val stop = NavigationTarget("学校", 31.2, 121.5)
        val route = NavigationTrip(NavigationTarget("家", 31.1, 121.4), listOf(stop))
        val snapshot = NavigationRouteSnapshot(active = MapActiveTrip(id, route))
        val state = NavigationMapState(snapshot = snapshot)
        val editor = InTripEditing({ "trip:1:path" }, { route }, { shown = it },
            { _, _, done -> done("预览") }, { _ -> error("must not submit") })
        val inputs = NavigationInputSession({}, {}, localPorts = { com.autovoice.business.api.TaskPortFactory { FakeTaskPort() } }, editing = editor, render = { error("unexpected task") },
            decode = { _, _ -> null })
        inputs.editRoute(state, state.copy(snapshot = snapshot.copy(stopping = "stop")), null)
        inputs.editRoute(state, NavigationMapState(), null)
        assertNull(shown)
        inputs.editRoute(state, state, null)
        val options = requireNotNull(shown)
        inputs.presented(options)
        inputs.editRoute(state, state, null)
        inputs.click(options, options.options.single().first)
        val current = requireNotNull(shown)
        assertNotSame(options, current)
        assertEquals("学校", current.options.single().second)
        inputs.presented(current)
        inputs.click(current, current.options.single().first)
        assertEquals(Step.CONFIRM_TRIP, shown?.step)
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

    @Test fun auditWallClockChangeMustNotExtendChoiceAfterTimeout() {
        now = 1_000_000L
        pause()
        val timeout = requireNotNull(onTimeout)
        // Timer reaches its due time after a wall-clock adjustment back past the display instant.
        now = 999_999L
        timeout()
        say("刚才西站选第二个")
        assertNull(session.current?.context?.trip?.stops?.single()?.selected)
    }

    @Test fun sleepPastDeadlineRejectsVoiceClickAndAddressBookWithoutTimer() {
        say("导航到车站", true)
        val panel = requireNotNull(shown)
        session.presented(panel)
        now = delayMs - 1
        assertNotNull(session.summary())
        ++now
        assertNull(session.summary())
        assertNull(session.takeForAddressBook(panel, "p1"))
        assertEquals("选择已过期，请重新查询", session.click(panel, "p1"))
        say("选第二个")
        assertNull(session.current?.context?.trip?.stops?.single()?.selected)
    }

    @Test fun resumeKeepsDeadlineAndObsoleteTimersCannotEndReplacement() {
        pause()
        val first = requireNotNull(onTimeout)
        val original = delayMs
        now += 100
        say("继续导航")
        session.presented(requireNotNull(shown))
        assertEquals(original - 100, delayMs)
        first()
        assertNotNull(session.current)
        val resumed = requireNotNull(onTimeout)
        session.reset()
        say("重新导航到车站", true)
        session.presented(requireNotNull(shown))
        resumed()
        assertNotNull(session.current)
        val latest = requireNotNull(onTimeout)
        latest()
        latest()
        assertNull(session.current)
    }

    @Test fun immediateStartRequiresEligibleTripAndDisplayedPermission() {
        for (purpose in Purpose.entries) for (multi in listOf(false, true)) {
            for (replacing in listOf(null, "old")) for (offered in listOf(false, true)) {
                val stops = List(if (multi) 2 else 1) { Stop("s$it", "车站", choices) }
                val state = decide(TripState.empty(), TripEvent.Offer(Trip(purpose, stops), replacing)).next
                val eligible = purpose == Purpose.NAVIGATE && !multi && replacing == null
                assertEquals(eligible, state.canOfferStart)
                val choice = decide(state, TripEvent.Choose("s0", "p1", "turn", offered))
                assertEquals(eligible && offered, choice.effects.any { it is TripEffect.Prepare })
                assertFalse(choice.effects.any { it is TripEffect.Start })
            }
        }
    }

    @Test fun oldTimerClickAndCapturedTurnCannotAffectAReboundQuestionWithTheSameKey() {
        say("导航到车站", true)
        val old = requireNotNull(shown)
        session.presented(old)
        val timer = requireNotNull(onTimeout)
        session.capture("late", "选第一个")
        session.bindTasks { FakeTaskPort() }
        say("导航到车站", true)
        val next = requireNotNull(shown)
        session.presented(next)
        assertEquals(old.identity, next.identity)
        timer()
        session.click(old, "p0")
        session.adopt(AdoptedTurn("late", "选第一个"))
        assertSame(next, shown)
        assertNull(session.current!!.context.trip.stops.single().selected)
    }
}
