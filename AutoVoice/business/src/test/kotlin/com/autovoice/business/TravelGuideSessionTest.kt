package com.autovoice.business

import com.autovoice.common.api.ContentOperation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class TravelGuideSessionTest {
    private val starts = mutableListOf<Pair<String, String>>()
    private val cancels = mutableListOf<String>()
    private val snapshots = mutableListOf<TravelGuideSnapshot>()
    private val guide = TravelGuideSession(
        { segment, turn -> starts += segment to turn },
        cancels::add,
        snapshots::add,
    )

    @Test fun reviewedSpeechStopsOnErrorAndCannotResume() {
        val events = mutableListOf<String>()
        guide.onNarration = { id, text -> events += "$id:$text" }
        guide.admit("u", "s")
        guide.frame("u","s",ContentOperation.START,"")
        guide.frame("u","bad",ContentOperation.DELTA,"wrong","wrong")
        guide.frame("u","s",ContentOperation.DELTA,"**公园**","公园")
        guide.frame("u","s",ContentOperation.ERROR,"拒答")
        guide.frame("u","s",ContentOperation.DELTA,"late","late")
        assertEquals(listOf("u:公园","u:null"),events)
        assertEquals("拒答",snapshots.last().error)
    }

    @Test fun `stream identity and order guard the bounded document`() {
        guide.frame("u", "s", ContentOperation.START, "")
        guide.admit("u", "s")
        guide.frame("u", "s", ContentOperation.DELTA, "early")
        guide.frame("u", "wrong", ContentOperation.START, "")
        guide.frame("u", "s", ContentOperation.COMPLETE, "")
        guide.frame("u", "s", ContentOperation.START, "")
        guide.frame("wrong", "s", ContentOperation.DELTA, "foreign")
        guide.frame("u", "s", ContentOperation.DELTA, "x".repeat(24_001))
        val full = "a".repeat(24_000)
        guide.frame("u", "s", ContentOperation.DELTA, full)
        guide.frame("u", "s", ContentOperation.DELTA, "extra")
        guide.frame("u", "s", ContentOperation.COMPLETE, "")
        guide.frame("u", "s", ContentOperation.ERROR, "late")
        assertEquals(TravelGuideSnapshot("u", visible = true, markdown = full), snapshots.last())
        assertEquals(3, snapshots.size)
    }

    @Test fun `next command hides completed guide without cancelling or reopening it`() {
        guide.confirmTurn("trip")
        guide.admit("trip", "s")
        guide.frame("trip", "s", ContentOperation.START, "")
        guide.frame("trip", "s", ContentOperation.DELTA, "day one")
        guide.frame("trip", "s", ContentOperation.COMPLETE, "")
        guide.confirmTurn("trip")
        assertEquals(true, snapshots.last().visible)

        guide.confirmTurn("climate")
        assertFalse(snapshots.last().visible)
        guide.admit("trip", "s")
        guide.frame("trip", "s", ContentOperation.ERROR, "late")
        assertFalse(snapshots.last().visible)
        assertEquals(emptyList<String>(), cancels)
    }

    @Test fun `next command hides guide error without a replacement guide`() {
        guide.admit("trip", null)
        guide.confirmTurn("navigation")
        assertFalse(snapshots.last().visible)
    }

    @Test fun `replacement cancels only active stream and rejects retired admission and frames`() {
        guide.confirmTurn("old")
        guide.admit("old", "a")
        guide.confirmTurn("old")
        guide.confirmTurn("new")
        guide.admit("old", "a")
        guide.admit("new", "b")
        guide.frame("old", "a", ContentOperation.ERROR, "late")
        guide.dismiss("old")
        assertEquals(true, snapshots.last().visible)
        guide.dismiss("new")
        guide.frame("new", "b", ContentOperation.ERROR, "failed")
        guide.confirmTurn("next")
        assertEquals(listOf("a" to "old", "b" to "new"), starts)
        assertEquals(listOf("a"), cancels)
        assertEquals(TravelGuideSnapshot("new", error = "failed"), snapshots.last())
    }

    @Test fun `missing segment immediately reports an error without starting a stream`() {
        guide.admit("u", null)
        assertFalse(snapshots.last().generating)
        assertEquals(true, snapshots.last().error != null)
        assertEquals(0, starts.size)
    }

    @Test fun `transport loss ends generation and close prevents further admission`() {
        guide.admit("u", "s")
        guide.transportLost()
        val failed = snapshots.last()
        assertFalse(failed.generating)
        guide.frame("u", "s", ContentOperation.START, "")
        guide.frame("u", "s", ContentOperation.COMPLETE, "")
        assertEquals(failed, snapshots.last())
        guide.close()
        guide.frame("u", "s", ContentOperation.ERROR, "late")
        guide.transportLost()
        guide.admit("next", "b")
        assertFalse(snapshots.last().visible)
        assertEquals(1, starts.size)
    }
}
