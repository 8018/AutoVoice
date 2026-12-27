package com.autovoice.app.ui

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import com.autovoice.app.presentation.UiState
import com.autovoice.app.withDocument
import com.autovoice.app.withReply

class TypewriterTest {
    @Test fun captionAndOverlayCanBothRevealTheSameAnswerOnce() {
        val body = "今日要闻".repeat(30)
        val initial = UiState(admittedTurn = "a")
        val caption = initial.withReply(body)
        assertEquals("a", caption.documentTurn)
        assertTrue(caption.revealClaim!!.compareAndSet(false, true))
        assertTrue(caption.overlayRevealClaim!!.compareAndSet(false, true))
        assertSame(caption, caption.withReply(body))
        assertSame(caption.revealClaim, caption.withDocument("a", body, true).revealClaim)
        assertSame(caption, caption.withDocument("old", body, true))
        assertNull(initial.withReply("已关闭").documentTurn)
    }

    @Test fun firstFrameAndEveryTickShowOnlyOneCharacter() {
        val clock = TypewriterController()
        assertEquals(1, clock.advance(0, 500))
        assertEquals(1, clock.advance(39, 500))
        assertEquals(2, clock.advance(40, 500))
        assertEquals(3, clock.advance(3000, 500))
        assertEquals(3, clock.advance(3000, 500))
        assertEquals(4, clock.advance(3040, 500))
    }

    @Test fun streamDoesNotAccumulateCreditAndPunctuationPauses() {
        val clock = TypewriterController()
        assertEquals(0, clock.advance(0, 0))
        assertEquals(1, clock.advance(1, 1))
        assertEquals(1, clock.advance(300, 1))
        assertEquals(2, clock.advance(2000, 300) { 120 })
        assertEquals(2, clock.advance(2159, 300))
        assertEquals(3, clock.advance(2160, 300))
        for (n in 4..300) assertEquals(n, clock.advance(2160L + 40L * (n - 3), 300))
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
