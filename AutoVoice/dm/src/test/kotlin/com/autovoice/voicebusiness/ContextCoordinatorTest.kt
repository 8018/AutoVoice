package com.autovoice.voicebusiness

import com.autovoice.business.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ContextCoordinatorTest {
    @Test fun onlyAdoptedExchangesReachTheNextSnapshot() {
        val context = ContextCoordinator(emptyList())
        context.capture("a", "第二个")
        context.reply("a", "未经仲裁的回复")
        assertEquals(emptyList<Any>(), context.freeze("b")["history"])
        context.adopt(AdoptedTurn("a", "第一个", cloud = false))
        context.reply("a", "选择第一站")
        assertEquals(listOf(mapOf("user" to "第一个", "assistant" to "选择第一站")),
            context.freeze("c")["history"])
        assertEquals(emptyList<Any>(), context.freeze("b")["history"])
    }

    @Test fun providersReceiveTheInputTurnEvenWhenTransportReadsLater() {
        val reads = mutableListOf<String>()
        val coordinator = ContextCoordinator(listOf(BusinessContextProvider { turnId ->
            reads += turnId
            DomainSummary("navigation", mapOf("turn" to turnId), true)
        }))
        coordinator.capture("old", "第一个")
        coordinator.capture("new", "第二个")
        val old = coordinator.freeze("old")
        assertEquals(listOf("old", "new"), reads)
        assertEquals(mapOf("navigation" to mapOf("turn" to "old")), old["domains"])
    }

    @Test fun freezesOnceAndScopesAcceptedHistory() {
        var value = "one"
        val context = ContextCoordinator(listOf(BusinessContextProvider {
            DomainSummary("navigation", mapOf("status" to value), true)
        }))
        val first = context.freeze("a")
        value = "two"
        assertSame(first, context.freeze("a"))
        context.capture("a", "第二个")
        context.adopt(AdoptedTurn("a", ""))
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

    @Test fun isolatesBrokenProvidersAndKeepsLateFocusWithinBudget() {
        val providers = List(6) { i -> BusinessContextProvider { DomainSummary("d$i", emptyMap()) } }
        val context = ContextCoordinator(providers + listOf(
            BusinessContextProvider { error("unavailable") },
            BusinessContextProvider { DomainSummary("bad.name", emptyMap(), true) },
            BusinessContextProvider { DomainSummary("navigation",
                mapOf("bad key" to "ignore", "focusedStop" to "中".repeat(63) + "🚙"), true) },
        ))
        val frozen = context.freeze("a")
        assertEquals("navigation", frozen["focus"])
        val domains = frozen["domains"] as Map<*, *>
        assertEquals(6, domains.size)
        assertEquals(mapOf("focusedStop" to "中".repeat(63)), domains["navigation"])
    }

    @Test fun conflictingSourcesCannotAssignFocus() {
        val duplicate = BusinessContextProvider { DomainSummary("navigation", emptyMap(), true) }
        val context = ContextCoordinator(listOf(duplicate, duplicate))
        assertEquals(emptyMap<String, Any>(), context.freeze("a")["domains"])
        assertNull(context.freeze("a")["focus"])
    }

    @Test fun appliedDomainOnlyHintsTheNextTurnWithoutAnOpenQuestion() {
        var question = false
        val context = ContextCoordinator(listOf(
            BusinessContextProvider { DomainSummary("climate", mapOf("power" to "on")) },
            BusinessContextProvider { DomainSummary("navigation", emptyMap(), question) },
        ))
        assertNull(context.freeze("1")["focus"])
        context.applied("1", "climate")
        assertEquals("climate", context.freeze("2")["focus"])
        context.applied("1", "climate")
        assertNull(context.freeze("3")["focus"])
        context.applied("3", "climate")
        question = true
        assertEquals("navigation", context.freeze("4")["focus"])
        question = false
        context.applied("4", "climate")
        context.reset()
        assertNull(context.freeze("5")["focus"])
    }
}
