package com.autovoice.voicebusiness

import com.autovoice.business.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ContextCoordinatorTest {
    @Test fun freezesOnceAndScopesAcceptedHistory() {
        var value = "one"
        val context = ContextCoordinator(listOf(BusinessContextProvider {
            DomainSummary("navigation", mapOf("status" to value), true)
        }))
        val first = context.freeze("a")
        value = "two"
        assertSame(first, context.freeze("a"))
        context.capture("a", "第二个")
        context.reply("a", "已选择")
        context.reply("a", "重复")
        val second = context.freeze("b")
        assertEquals("navigation", second["focus"])
        assertEquals(listOf(mapOf("user" to "第二个", "assistant" to "已选择")), second["history"])
        assertTrue(second.toString().contains("two"))
        context.reset()
        context.reply("b", "迟到")
        assertEquals(emptyList<Any>(), context.freeze("c")["history"])
    }
}
