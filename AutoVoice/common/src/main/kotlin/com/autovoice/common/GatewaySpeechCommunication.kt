package com.autovoice.common

import com.autovoice.common.api.SpeechAsrListener
import com.autovoice.common.api.SpeechCommunication
import com.autovoice.common.api.SpeechNluListener
import com.autovoice.common.api.SpeechSubscription
import com.autovoice.voicecore.DecisionEntry
import com.autovoice.voicecore.GatewayMessage
import com.autovoice.voicecore.Reply
import com.google.gson.JsonObject

/** Correlates gateway speech events before delivering them to independently subscribed engines. */
class GatewaySpeechCommunication internal constructor(
    private val bridge: GatewayBridge,
    private val sendText: suspend (String, String) -> Reply,
    private val sendAudio: suspend (ByteArray, String) -> Reply,
    private val lease: GatewayConnectionOwner.Lease?,
    private val ownsChat: () -> Boolean,
) : SpeechCommunication {
    constructor(
        bridge: GatewayBridge,
        sendText: suspend (String, String) -> Reply,
        sendAudio: suspend (ByteArray, String) -> Reply,
    ) : this(bridge, sendText, sendAudio, null, { true })

    override suspend fun requestText(turnId: String, text: String): Reply = sendText(turnId, text)

    override suspend fun requestAudio(segment: ByteArray, turnId: String): Reply = sendAudio(segment, turnId)

    override fun subscribeAsr(listener: SpeechAsrListener): SpeechSubscription {
        val registration = bridge.register(setOf("asr_turn_started", "asr_partial")) { message ->
            if (lease?.active?.get() == false) return@register
            val payload = message.payload
            when (message.type) {
                "asr_turn_started" -> bridge.progressTurn(message, lease)?.let(listener::onTurnEstablished)
                "asr_partial" -> {
                    val text = payload.string("text") ?: return@register
                    val turn = turnForText(message) ?: return@register
                    listener.onTranscript(text, payload.isFinal(), turn)
                }
                else -> Unit
            }
        }
        return SpeechSubscription { registration.unregister() }
    }

    override fun subscribeNlu(listener: SpeechNluListener): SpeechSubscription {
        val registration = bridge.register(setOf("decision", "reply_partial", "pending")) { message ->
            if (lease?.active?.get() == false) return@register
            val payload = message.payload
            when (message.type) {
                "decision" -> if (lease == null || bridge.waits.ownsDecision(lease, payload, message.connectionEpoch)) {
                    decision(payload)?.let(listener::onDecision)
                }
                "reply_partial" -> {
                    val text = payload.string("text") ?: return@register
                    val turn = turnForText(message) ?: return@register
                    listener.onReplyText(text, payload.isFinal(), turn)
                }
                "pending" -> bridge.progressTurn(message, lease)?.let(listener::onPending)
                else -> Unit
            }
        }
        return SpeechSubscription { registration.unregister() }
    }

    private fun turnForText(message: GatewayMessage): String? =
        if (message.payload.get("chat")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) "".takeIf { ownsChat() }
        else bridge.progressTurn(message, lease)

    private fun JsonObject.string(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.isFinal(): Boolean = get("isFinal")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false

    private fun decision(payload: JsonObject): DecisionEntry? {
        val arbiter = payload.string("arbiter") ?: return null
        val route = payload.string("route") ?: return null
        val reason = payload.string("reason") ?: return null
        val timestamp = payload.get("timestampMs")?.takeIf { it.isJsonPrimitive }?.asLong ?: System.currentTimeMillis()
        return DecisionEntry(arbiter, route, reason, payload.string("utteranceId").orEmpty(), timestamp)
    }
}
