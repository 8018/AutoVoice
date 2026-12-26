package com.autovoice.business

import com.autovoice.common.api.ContentFrame
import com.autovoice.common.api.ContentOperation
import com.autovoice.common.api.ContentStreamGatewayPort
import com.autovoice.common.api.SpeechSubscription
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class BusinessGatewayBindingsTest {
    private class Port : ContentStreamGatewayPort {
        override var connectionEpoch = 7L
        lateinit var news: (ContentFrame) -> Unit
        lateinit var document: (ContentFrame) -> Unit
        lateinit var lost: () -> Unit
        val hooks = mutableSetOf<() -> Unit>()
        val cancelled = mutableListOf<Triple<String, String, Long>>()
        var unregistered = 0
        var closed = false

        override fun contentTarget(turnId: String) = connectionEpoch to "segment-$turnId"
        override fun onEpochClosed(epoch: Long, onClosed: (Long, Throwable) -> Unit): AutoCloseable {
            val hook = { onClosed(epoch, IllegalStateException("retired")) }
            hooks.add(hook)
            return AutoCloseable { hooks.remove(hook) }
        }
        override fun observeLost(onLost: () -> Unit) { lost = onLost }
        override fun onNews(listener: (ContentFrame) -> Unit): SpeechSubscription {
            news = listener
            return SpeechSubscription { unregistered++ }
        }
        override fun onDocument(listener: (ContentFrame) -> Unit): SpeechSubscription {
            document = listener
            return SpeechSubscription { unregistered++ }
        }
        override fun newsStart(segmentId: String, turnId: String, epoch: Long) {
            assertEquals("news", turnId)
            assertEquals(contentTarget(turnId), epoch to segmentId)
        }
        override fun travelStart(segmentId: String, turnId: String, epoch: Long) {
            assertEquals("guide", turnId)
            assertEquals(contentTarget(turnId), epoch to segmentId)
        }
        override fun cancelTurn(segmentId: String, reason: String, epoch: Long) {
            cancelled.add(Triple(segmentId, reason, epoch))
        }
        override fun close() { closed = true }

        fun publish(epoch: Long, seq: Int, operation: ContentOperation, text: String = "") {
            news(ContentFrame(epoch, "news", "segment-news", operation, text, null, seq))
            document(ContentFrame(epoch, "guide", "segment-guide", operation, text, null, seq))
        }
    }

    @Test fun bothStreamsRequireCurrentEpochAndRetireTogether() {
        val port = Port()
        val guides = mutableListOf<TravelGuideSnapshot>()
        val news = mutableListOf<String>()
        var lost = false
        BusinessGatewayBindings(port, guides::add) { lost = true }.use { bindings ->
            bindings.news.begin("news") { body, _ -> news.add(body) }
            bindings.startTravelGuide("guide")
            port.publish(7, 0, ContentOperation.START)
            port.publish(6, 1, ContentOperation.DELTA, "stale")
            port.publish(7, 1, ContentOperation.DELTA, "live")
            port.connectionEpoch++
            port.publish(7, 2, ContentOperation.DELTA, "retired")
            port.publish(8, 2, ContentOperation.DELTA, "another")
            assertEquals(listOf("live"), news)
            assertEquals("live", guides.last().markdown)
            assertEquals(2, port.hooks.size)
            port.hooks.forEach { it() }
            assertEquals(2, news.size)
            assertNotNull(guides.last().error)
            port.lost()
            assertTrue(lost)
        }
        assertTrue(port.closed)
        assertTrue(port.hooks.isEmpty())
        assertEquals(2, port.unregistered)
    }

    @Test fun cancellationUsesOriginalTargetAndReleasesItsHook() {
        val port = Port()
        BusinessGatewayBindings(port, {}).use { bindings ->
            bindings.news.begin("news") { _, _ -> fail<Unit>("cancelled briefing published") }
            bindings.startTravelGuide("guide")
            port.connectionEpoch++
            bindings.news.cancel("news")
            bindings.travelGuide.confirmTurn("other")
            assertEquals(listOf(
                Triple("segment-news", "news_cancelled", 7L),
                Triple("segment-guide", "new_admitted_turn", 7L),
            ), port.cancelled)
            assertTrue(port.hooks.isEmpty())
        }
    }
}
