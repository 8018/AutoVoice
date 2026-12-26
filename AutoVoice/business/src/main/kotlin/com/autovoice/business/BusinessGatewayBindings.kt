package com.autovoice.business

import com.autovoice.common.api.ContentStreamGatewayPort

/** Owns the news and document protocols on its own gateway lease. */
class BusinessGatewayBindings(
    private val port: ContentStreamGatewayPort,
    onGuideChanged: (TravelGuideSnapshot) -> Unit,
    private val onLost: () -> Unit = {},
) : AutoCloseable {
    // Access each binding under its session monitor, including retirement and
    // frame dispatch. Never resolve a segment again after publishing admission.
    private inner class Content {
        private var target: Pair<Long, String>? = null
        private var hook: AutoCloseable? = null

        fun resolve(turn: String): String? {
            target = port.contentTarget(turn)
            return target?.second
        }

        fun bind(session: Any, lost: () -> Unit): Long {
            val owner = requireNotNull(target)
            hook?.close()
            hook = port.onEpochClosed(owner.first) { _, _ ->
                synchronized(session) {
                    if (target === owner) {
                        target = null
                        lost()
                    }
                }
            }
            return owner.first
        }

        fun accepts(epoch: Long) = epoch == target?.first && epoch == port.connectionEpoch

        fun cancel(segment: String, reason: String) {
            val epoch = target?.first ?: return
            clear()
            port.cancelTurn(segment, reason, epoch)
        }

        fun clear() {
            hook?.close()
            target = null
            hook = null
        }
    }

    private val briefing = Content()
    private val guide = Content()
    val news: NewsBriefingSession = NewsBriefingSession(briefing::resolve, ::startNews) {
        briefing.cancel(it, "news_cancelled")
    }

    private fun startNews(segment: String, turn: String) =
        port.newsStart(segment, turn, briefing.bind(news, news::lost))

    private val newsRegistration = port.onNews { frame ->
        synchronized(news) {
            if (briefing.accepts(frame.connectionEpoch))
                news.frame(frame.turnId, frame.segmentId, frame.sequence, frame.operation, frame.text, frame.speech)
        }
    }
    val travelGuide: TravelGuideSession = TravelGuideSession(
        startStream = ::startGuide,
        cancelStream = { guide.cancel(it, "new_admitted_turn") },
        publish = onGuideChanged,
    )
    private val documentRegistration = port.onDocument { frame ->
        synchronized(travelGuide) {
            if (guide.accepts(frame.connectionEpoch))
                travelGuide.frame(frame.turnId, frame.segmentId, frame.operation, frame.text, frame.speech)
        }
    }

    init {
        port.observeLost {
            this@BusinessGatewayBindings.onLost()
        }
    }

    private fun startGuide(segment: String, turn: String) =
        port.travelStart(segment, turn, guide.bind(travelGuide, travelGuide::transportLost))

    fun startTravelGuide(turn: String) = travelGuide.admitResolved(turn, guide::resolve)

    override fun close() {
        try {
            newsRegistration.unregister()
            documentRegistration.unregister()
            synchronized(news) { briefing.clear(); news.lost() }
            synchronized(travelGuide) { travelGuide.close(); guide.clear() }
        } finally {
            port.close()
        }
    }
}
