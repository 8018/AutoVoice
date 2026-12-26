package com.autovoice.business.navigation

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class NavigationTimingTest {
    private var now = 100L
    private val session = NavigationRouteSession { now }
    private val trip = MapTripIdentity("trip", 1, "path")

    init {
        val start = MapStart("trip", "plan", "path")
        session.restoreStart(start)
        assertTrue(session.started(start))
    }

    @Test fun guidanceAdjustmentsAreBoundedAtExecutionTime() {
        assertEquals(0, PresentationVoiceCommand.AdjustVolume(-10).applyTo(5))
        assertEquals(100, PresentationVoiceCommand.AdjustVolume(10).applyTo(95))
        assertEquals(55, PresentationVoiceCommand.AdjustVolume(10).applyTo(45))
    }

    @Test fun progressHasOneInclusiveDeadline() {
        val value = MapProgress(trip, now, 5, 7)
        assertFalse(value.isFresh(now - 1))
        assertTrue(session.progress(value))
        now += 30_000
        assertEquals(value, session.freshProgress())
        assertEquals(1L, value.expiryDelay(now))
        now++
        assertNull(session.freshProgress())
        assertEquals(0L, value.expiryDelay(now))
    }

    @Test fun lateResultsAndExpiredCandidatesCannotBeUsedEvenBeforeTimerRuns() {
        assertEquals(trip, session.beginSearch("first"))
        val first = session.snapshot.search!!
        assertFalse(first.isFresh(now - 1))
        now += 12_000
        assertNull(session.snapshot.currentSearch(now))
        assertFalse(session.searchResults("first", trip, emptyList()))
        session.beginSearch("next")
        now += 11_999
        assertFalse(session.expireSearch(first))
        assertFalse(session.searchResults("first", trip, emptyList()))
        assertTrue(session.searchResults("next", trip, emptyList()))
        val candidates = session.snapshot.search!!
        assertFalse(session.searchResults("next", trip, emptyList()))
        now += 29_999
        assertSame(candidates, session.snapshot.currentSearch(now))
        assertFalse(session.expireSearch(candidates))
        now++
        assertNull(session.snapshot.currentSearch(now))
        assertTrue(session.expireSearch(candidates))
        assertNull(session.snapshot.search)
    }

    @Test fun voiceIntentIsBoundToTheCurrentRouteAndSearch() {
        session.beginSearch("one")
        val state = session.snapshot
        fun command(text: String) = state.voiceCommand(state.tripKey(), text, false, now)
        assertEquals(NavigationVoiceCommand.Distance, command(" 还剩 多远？"))
        assertEquals(NavigationVoiceCommand.Duration, command("还有多久"))
        assertEquals(NavigationVoiceCommand.Eta, command("几点到"))
        assertEquals(NavigationVoiceCommand.Stop, command("确认结束导航"))
        assertEquals(NavigationVoiceCommand.Resume(true), command("继续导航"))
        assertEquals(NavigationVoiceCommand.Search(MapAlongCategory.TOILET), command("沿途找卫生间"))
        assertEquals(NavigationVoiceCommand.Cancel(state.search), command("取消沿途搜索"))
        assertNull(command("不要取消沿途搜索"))
        assertEquals(NavigationVoiceCommand.Changed, state.voiceCommand("stale", "导航静音", false, now))
        assertEquals(NavigationVoiceCommand.Changed, state.voiceCommand(state.tripKey(), "几点到", true, now))
        now += 12_000
        assertEquals(NavigationVoiceCommand.Cancel(null), command("取消沿途搜索"))
    }
}
