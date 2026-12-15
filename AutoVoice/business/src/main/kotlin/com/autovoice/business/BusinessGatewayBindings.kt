package com.autovoice.business

import com.autovoice.common.GatewayConnectionOwner
import com.autovoice.common.SessionRecovery
import com.autovoice.voicebusiness.navigation.NavigationTaskContextRef

/** Owns the task context and document protocols on its own gateway lease. */
class BusinessGatewayBindings(
    owner: GatewayConnectionOwner,
    onGuideChanged: (TravelGuideSnapshot) -> Unit,
    onNavigationContextMissing: (NavigationTaskContextRef) -> Unit,
    onSessionRecovery: (String, Boolean) -> Unit,
    private val onLost: () -> Unit = {},
) : AutoCloseable {
    private val lease = owner.acquire()
    val news = NewsBriefingSession(lease.bridge::segmentForTurn, lease.protocol::newsStart) {
        lease.protocol.cancelTurn(it, "news_cancelled")
    }
    private val newsRegistration = lease.bridge.register(setOf("news_stream")) { message ->
        fun field(key: String) = message.payload.get(key)?.takeIf { it.isJsonPrimitive }?.asString
        // The current Android channel does not negotiate conversation-scoped transport.
        if (field("conversationId") != null) return@register
        if (field("segmentId")?.startsWith("text-") == true &&
            field("requestId") != field("utteranceId")) return@register
        news.frame(field("utteranceId") ?: return@register, field("segmentId") ?: return@register,
            field("seq")?.toIntOrNull() ?: -1, field("operation").orEmpty(),
            field("text").orEmpty(), field("speakText"))
    }
    val travelGuide = TravelGuideSession(
        startStream = lease.protocol::travelStart,
        cancelStream = { lease.protocol.cancelTurn(it, "new_admitted_turn") },
        publish = onGuideChanged,
    )
    private val navigation = GatewayNavigationContextChannel(
        lease.bridge, lease.protocol, { lease.ready }, { lease.sessionId }, onNavigationContextMissing,
    )
    private val documentRegistration = lease.bridge.register(setOf("document_stream")) { message ->
        val payload = message.payload
        val turn = payload.get("utteranceId")?.takeIf { it.isJsonPrimitive }?.asString ?: return@register
        val segment = payload.get("segmentId")?.takeIf { it.isJsonPrimitive }?.asString ?: return@register
        if (payload.get("format")?.asString != "text/markdown") return@register
        val operation = payload.get("operation")?.asString ?: return@register
        val text = payload.get("text")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        travelGuide.frame(turn, segment, operation, text)
    }

    init {
        lease.observe(object : GatewayConnectionOwner.Listener {
            override fun onLost() {
                news.lost()
                travelGuide.transportLost()
                this@BusinessGatewayBindings.onLost()
            }
            override fun onReady(sessionId: String, recovery: SessionRecovery) {
                onSessionRecovery(recovery.state, recovery.navigationCandidatesValid)
            }
        })
    }

    fun startTravelGuide(turn: String) = travelGuide.admit(turn, lease.bridge.segmentForTurn(turn))
    fun sendNavigationSelectionStart(context: NavigationTaskContextRef) = navigation.publish(context)

    override fun close() {
        lease.close()
        newsRegistration.unregister()
        news.lost()
        documentRegistration.unregister()
        navigation.close()
        travelGuide.close()
    }
}
