package com.autovoice.business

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
        guide.frame("u","s","start","")
        guide.frame("u","bad","delta","wrong","wrong")
        guide.frame("u","s","delta","**公园**","公园")
        guide.frame("u","s","error","拒答")
        guide.frame("u","s","delta","late","late")
        assertEquals(listOf("u:公园","u:null"),events)
        assertEquals("拒答",snapshots.last().error)
    }

    @Test fun `stream identity and order guard the bounded document`() {
        guide.frame("u", "s", "start", "")
        guide.admit("u", "s")
        guide.frame("u", "s", "delta", "early")
        guide.frame("u", "wrong", "start", "")
        guide.frame("u", "s", "complete", "")
        guide.frame("u", "s", "start", "")
        guide.frame("wrong", "s", "delta", "foreign")
        guide.frame("u", "s", "delta", "x".repeat(24_001))
        val full = "a".repeat(24_000)
        guide.frame("u", "s", "delta", full)
        guide.frame("u", "s", "delta", "extra")
        guide.frame("u", "s", "complete", "")
        guide.frame("u", "s", "error", "late")
        assertEquals(TravelGuideSnapshot("u", visible = true, markdown = full), snapshots.last())
        assertEquals(3, snapshots.size)
    }

    @Test fun `next command hides completed guide without cancelling or reopening it`() {
        guide.confirmTurn("trip")
        guide.admit("trip", "s")
        guide.frame("trip", "s", "start", "")
        guide.frame("trip", "s", "delta", "day one")
        guide.frame("trip", "s", "complete", "")
        guide.confirmTurn("trip")
        assertEquals(true, snapshots.last().visible)

        guide.confirmTurn("climate")
        assertFalse(snapshots.last().visible)
        guide.admit("trip", "s")
        guide.frame("trip", "s", "error", "late")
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
        guide.frame("old", "a", "error", "late")
        guide.dismiss("old")
        assertEquals(true, snapshots.last().visible)
        guide.dismiss("new")
        guide.frame("new", "b", "error", "failed")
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
        guide.frame("u", "s", "start", "")
        guide.frame("u", "s", "complete", "")
        assertEquals(failed, snapshots.last())
        guide.close()
        guide.frame("u", "s", "error", "late")
        guide.transportLost()
        guide.admit("next", "b")
        assertFalse(snapshots.last().visible)
        assertEquals(1, starts.size)
    }
}
