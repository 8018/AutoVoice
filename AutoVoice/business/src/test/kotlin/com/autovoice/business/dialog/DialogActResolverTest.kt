package com.autovoice.business.dialog

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class DialogActResolverTest {
    @Test fun `candidate ordinals are normalized without retaining wake word`() {
        assertEquals("第二个", DialogActResolver.normalizeCandidateAnswer("小麦小麦，我选第二个？"))
        assertEquals("第二个", DialogActResolver.normalizeCandidateAnswer("第两号"))
        assertEquals("确认", DialogActResolver.normalizeCandidateAnswer("确认"))
    }

    @Test fun `resolver classifies dialog acts but does not enforce candidate bounds`() {
        assertEquals(DialogActKind.SELECT, DialogActResolver.resolve("第二家").kind)
        assertEquals(1, DialogActResolver.resolve("第二家").selectedIndex)
        val outOfRange = DialogActResolver.resolve("第五个", optionCount = 3)
        assertEquals(DialogActKind.SELECT, outOfRange.kind)
        assertEquals(4, outOfRange.selectedIndex)
        assertEquals(DialogActKind.CONFIRM, DialogActResolver.resolve("确认导航").kind)
        assertEquals(DialogActKind.CANCEL, DialogActResolver.resolve("取消").kind)
        assertEquals(DialogActKind.DISMISS, DialogActResolver.resolve("退出对话").kind)
        assertEquals(DialogActKind.REPEAT, DialogActResolver.resolve("还有哪些").kind)
        assertEquals(DialogActKind.NEW_REQUEST, DialogActResolver.resolve("导航去机场").kind)
    }

    @Test fun `reminder shares the candidate grammar and never selects an option`() {
        assertEquals("请选择目的地", DialogActResolver.reminder("请选择目的地", "还有哪些"))
        assertEquals("", DialogActResolver.reminder("请选择目的地", " "))
        assertNull(DialogActResolver.reminder("请选择目的地", "第一个"))
    }
}
