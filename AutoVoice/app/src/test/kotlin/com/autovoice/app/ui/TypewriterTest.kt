package com.autovoice.app.ui

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TypewriterTest {
    @Test fun burstAndStall() {
        val clock = TypewriterController()
        assertEquals(8,clock.advance(0,20))
        assertEquals(11,(10..100 step 10).map { clock.advance(it.toLong(),20) }.last())
        assertEquals(11,clock.advance(3000,11))
        assertTrue(clock.advance(5200,211) in 11..15)
        assertEquals(listOf(30,50,50,90), listOf(40,41,100,101).map(::rate))
    }

    @Test fun incompleteMarkup() {
        val raw = "从[孤山](https://example.org)出发"
        for (i in 1 until raw.indexOf(')') + 1) assertFalse(safeTail(raw.take(i)).contains("https"))
        assertEquals(raw,safeTail(raw))
        assertEquals("从西湖",safeTail("从**西湖"))
        assertEquals("早上",safeTail("早上09:3"))
        assertEquals("正文",safeTail("正文*"))
    }

    @Test fun noPartialValueOrHiddenUrlInLength() {
        assertFalse(longAnswer("[西湖](https://example.org/" + "a".repeat(100) + ")"))
        assertEquals("气温", safeTail("气温24°"))
        assertEquals("出门", safeTail("出门👨‍"))
        assertEquals("", safeTail("## 半个标"))
        assertEquals("## 标题完整\n正文", safeTail("## 标题完整\n正文"))
    }

    @Test fun longTextOnly() {
        assertFalse(longAnswer("好".repeat(59)))
        assertTrue(longAnswer("好".repeat(60)))
        assertTrue(longAnswer("## 新闻\n第一条\n\n第二条"))
    }
}
