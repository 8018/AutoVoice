package com.autovoice.app.navigation

import com.autovoice.gatewayclient.NavigationProposalWire
import com.autovoice.navigation.*
import com.autovoice.protocol.navigation.NavigationWire
import com.autovoice.business.api.TaskKey
import com.autovoice.business.navigation.InputSnapshot
import com.autovoice.voicecore.GatewayMessage
import com.google.gson.JsonObject

internal fun TaskKey.base() = NavigationWire.Base(originRecordId, ver.toLong(), sessionId)

/** Only the application knows both the T02 wire contract and the device domain. */
internal class NavigationWireAdapter(private val savedPlace: (String) -> Place? = { null }) {
    fun decode(frame: GatewayMessage, input: InputSnapshot): TripEvent.Offer? {
        if (frame.type !in setOf("reply", "audio_reply_end")) return null
        val message = NavigationProposalWire.decode(frame.type, frame.payload) ?: return null
        if (message.reference.turnId() != input.turnId || message.reference.base() != input.stamp.key?.base()) {
            return null
        }
        return decodeResolution(message.payload["navigationProposal"].asJsonObject)?.let { TripEvent.Offer(it) }
    }

    /** Call only after NavigationProposalWire validates the proposal or REFINE response. */
    fun decodeResolution(body: JsonObject): Trip? = runCatching {
        fun routing(field: String) = body[field].asJsonArray.mapNotNull {
            it.asString.takeUnless { name -> name == "DEFAULT" && field == "preferences" }?.let(Routing::valueOf)
        }.toSet()
        val stops = body["stops"].asJsonArray.map { element ->
            val item = element.asJsonObject
            val id = item["stopId"].asString
            when {
                item.has("missing") -> Stop(id, item["missing"].asString, emptyList())
                item.has("savedRef") -> saved(id, item["savedRef"].asString)
                else -> {
                    val choices = item["candidates"].asJsonArray.map { value ->
                        val candidate = value.asJsonObject
                        val point = candidate["point"].asJsonObject
                        Place(candidate["id"].asString, candidate["name"].asString,
                            Point(point["lat"].asDouble, point["lon"].asDouble, Crs.valueOf(point["crs"].asString)),
                            evidenceRef = candidate["evidenceRef"].asString)
                    }
                    Stop(id, choices.first().name, choices)
                }
            }
        }
        Trip(Purpose.valueOf(body["purpose"].asString), stops,
            routing("preferences"), routing("requirements"), body["queryRef"].asString)
    }.getOrNull()

    private fun saved(id: String, ref: String): Stop {
        val place = requireNotNull(savedPlace(ref))
        require(place.savedVersion != null && place.id == ref)
        return Stop(id, place.name, listOf(place))
    }
}

internal class NavigationEvidenceAdapter(
    private val query: suspend (Map<String, Any?>) -> com.google.gson.JsonObject?,
) : com.autovoice.business.navigation.EditEvidencePort {
    override suspend fun valid(identity: TaskKey, item: com.autovoice.business.navigation.EditEvidence): Boolean {
        val id = java.util.UUID.randomUUID().toString()
        val reference = NavigationWire.Reference(id, identity.base(), "edit-" + identity.ver)
        val response = query(mapOf(
            "operationId" to id, "navigationContext" to reference, "action" to "REVALIDATE",
            "queryRef" to item.query, "stopIds" to listOf(item.stop),
            "candidateIds" to listOf(item.place.id), "evidenceRefs" to listOf(item.place.evidenceRef),
        ))
        return response?.get("status")?.takeIf { it.isJsonPrimitive }?.asString == "VALID"
    }
}
