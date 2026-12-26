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

/** One wire codec for in-trip edits and departure checks. Preserve order and repeated stops. */
internal class NavigationEvidenceAdapter(
    private val query: suspend (Map<String, Any?>) -> JsonObject?,
) : com.autovoice.business.navigation.EditEvidencePort {
    private suspend fun read(
        context: NavigationWire.Reference, queryRef: String, fields: Map<String, Any?>,
    ): JsonObject? {
        if (queryRef.isBlank()) return null
        val result = query(fields + mapOf(
            "operationId" to context.turnId(), "navigationContext" to context, "queryRef" to queryRef,
        )) ?: return null
        val status = result["status"]?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
        return result.takeIf { status?.isString == true && status.asString == "VALID" }
    }

    suspend fun refine(
        context: NavigationWire.Reference, queryRef: String, effect: TripEffect.ResolveStop, adapter: NavigationWireAdapter,
    ): Trip? = read(context, queryRef, mapOf(
        "action" to "REFINE", "stopIds" to listOf(effect.stopId), "refinement" to effect.query,
    ))?.get("resolution")?.takeIf { it.isJsonObject }?.asJsonObject?.let(adapter::decodeResolution)

    suspend fun verify(
        context: NavigationWire.Reference, queryRef: String, selections: List<SelectionRef>,
    ): List<String>? {
        if (selections.isEmpty() || selections.any {
                it.stopId.isBlank() || it.candidateId.isBlank() || it.evidenceRef.isBlank()
            }) return null
        val expected = selections.map { it.evidenceRef }
        val result = read(context, queryRef, mapOf(
            "action" to "REVALIDATE", "stopIds" to selections.map { it.stopId },
            "candidateIds" to selections.map { it.candidateId }, "evidenceRefs" to expected,
        )) ?: return null
        val refs = result["evidenceRefs"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        if (refs.size() != expected.size || refs.any { !it.isJsonPrimitive || !it.asJsonPrimitive.isString }) return null
        return refs.map { it.asString }.takeIf { it == expected }
    }

    override suspend fun valid(identity: TaskKey, item: com.autovoice.business.navigation.EditEvidence): Boolean {
        val ref = item.place.evidenceRef ?: return false
        val context = NavigationWire.Reference(java.util.UUID.randomUUID().toString(), identity.base(), "edit-" + identity.ver)
        return verify(context, item.query, listOf(SelectionRef(item.stop, item.place.id, ref))) != null
    }
}
