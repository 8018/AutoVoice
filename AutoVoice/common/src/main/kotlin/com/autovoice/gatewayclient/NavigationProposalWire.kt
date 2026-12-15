package com.autovoice.gatewayclient

import com.autovoice.protocol.navigation.NavigationWire
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.ToNumberPolicy

/** Validate only the protocol extension. The task owner separately admits an adopted turn. */
internal object NavigationProposalWire {
    private val gson = GsonBuilder().setObjectToNumberStrategy(ToNumberPolicy.BIG_DECIMAL).create()

    fun decode(type: String, payload: JsonObject): NavigationWire.Reference? = try {
        NavigationWire.parse(type, gson.fromJson(payload, Map::class.java))
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: com.google.gson.JsonParseException) {
        null
    }
}
