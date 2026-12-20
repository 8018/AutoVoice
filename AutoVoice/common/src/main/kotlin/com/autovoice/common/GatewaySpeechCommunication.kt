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
class GatewaySpeechCommunication(
    private val bridge: GatewayBridge,
    private val sendText: suspend (String, String) -> Reply,
    private val sendAudio: suspend (ByteArray, String) -> Reply,
) : SpeechCommunication {
    override suspend fun requestText(turnId: String, text: String): Reply = sendText(turnId, text)

    override suspend fun requestAudio(segment: ByteArray, turnId: String): Reply = sendAudio(segment, turnId)

    override fun subscribeAsr(listener: SpeechAsrListener): SpeechSubscription {
        val registration = bridge.register(setOf("asr_turn_started", "asr_partial")) { message ->
            val payload = message.payload
            when (message.type) {
                "asr_turn_started" -> bridge.replySlot(message)?.let { listener.onTurnEstablished(it.utteranceId) }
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
            val payload = message.payload
            when (message.type) {
                "decision" -> decision(payload)?.let(listener::onDecision)
                "reply_partial" -> {
                    val text = payload.string("text") ?: return@register
                    val turn = turnForText(message) ?: return@register
                    listener.onReplyText(text, payload.isFinal(), turn)
                }
                "pending" -> bridge.replySlot(message)?.let { listener.onPending(it.utteranceId) }
                else -> Unit
            }
        }
        return SpeechSubscription { registration.unregister() }
    }

    private fun turnForText(message: GatewayMessage): String? =
        if (message.payload.get("chat")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) ""
        else bridge.replySlot(message)?.utteranceId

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
