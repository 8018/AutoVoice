package com.autovoice.business

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class NewsBriefingSessionTest {
    private val events = mutableListOf<Pair<String,String?>>()
    private val session = NewsBriefingSession({ "s" }, {_,_ -> }, {})
    private fun begin() {
        session.begin("t") { text, speech -> events.add(text to speech) }
        session.frame("t","s",0,"start","",null)
    }

    @Test fun playsOnlyMatchingFinalOnce() {
        begin()
        session.frame("old","s",1,"delta","旧",null)
        repeat(2) { session.frame("t","s",1,"delta","甲",null) }
        repeat(2) { session.frame("t","s",2,"complete","甲","jia") }
        assertEquals(listOf("甲" to null, "甲" to "jia"),events)
    }

    @Test fun moderationEndsNewsOnce() {
        begin()
        val refusal = "不支持这个问题，换个别的吧。"
        session.frame("t","s",1,"error",refusal,null)
        session.frame("t","s",2,"delta","迟到",null)
        assertEquals(refusal to refusal,events.single())
    }

    @Test fun missingSequenceNeverPlays() {
        begin()
        session.frame("t","s",2,"complete","甲","jia")
        assertEquals("",events.single().second)
    }

    @Test fun cancelRetainsReceivedText() {
        begin()
        session.frame("t","s",1,"delta","已收到",null)
        assertEquals("已收到",session.cancel("t"))
        session.frame("t","s",2,"complete","已收到","迟到")
        assertEquals(1,events.size)
    }

    @Test fun cancelRejectsLateText() {
        begin()
        session.cancel("t")
        session.frame("t","s",1,"delta","甲",null)
        assertTrue(events.isEmpty())
    }
}
