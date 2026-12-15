package com.autovoice.gatewayclient

import com.autovoice.protocol.navigation.NavigationWire
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.ToNumberPolicy

/** Validate only the protocol extension. The task owner separately admits an adopted turn. */
internal object NavigationProposalWire {
    private val gson = GsonBuilder().serializeNulls().setObjectToNumberStrategy(ToNumberPolicy.BIG_DECIMAL).create()

    class Message internal constructor(
        val type: String, val reference: NavigationWire.Reference, private val body: JsonObject,
    ) {
        val payload: JsonObject get() = body.deepCopy()
    }

    fun decode(type: String, payload: JsonObject): Message? = try {
        val copy = payload.deepCopy()
        NavigationWire.parse(type, gson.fromJson(copy, Map::class.java))?.let { Message(type, it, copy) }
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: com.google.gson.JsonParseException) {
        null
    }

    fun encode(message: Message): String = gson.toJson(mapOf("type" to message.type, "payload" to message.payload))

    /** Nullable fields such as the first turn's base must survive the Android outbound encoding. */
    fun encode(type: String, payload: Map<String, Any?>): String =
        encode(requireNotNull(decode(type, gson.toJsonTree(payload).asJsonObject)))
}
