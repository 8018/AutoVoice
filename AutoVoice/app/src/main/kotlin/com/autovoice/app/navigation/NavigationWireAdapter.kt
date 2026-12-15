package com.autovoice.app.navigation

import com.autovoice.gatewayclient.NavigationProposalWire
import com.autovoice.navigation.*
import com.autovoice.protocol.navigation.NavigationWire
import com.autovoice.voicebusiness.dialog.TaskIdentity
import com.autovoice.voicebusiness.navigation.InputSnapshot
import com.autovoice.voicecore.GatewayMessage
import com.autovoice.voicecore.Intent
import com.google.gson.JsonObject
import com.google.gson.JsonParser

internal fun TaskIdentity.base() = NavigationWire.Base(taskId, revision, interactionId)

/** Only the application knows both the T02 wire contract and the device domain. */
internal class NavigationWireAdapter(private val savedPlace: (String) -> Place? = { null }) {
    fun decode(frame: GatewayMessage, input: InputSnapshot): TripEvent.Offer? {
        if (frame.type !in setOf("reply", "audio_reply_end")) return null
        val message = NavigationProposalWire.decode(frame.type, frame.payload) ?: return null
        if (message.reference.turnId() != input.turnId || message.reference.base() != input.stamp.identity?.base()) {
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

    /** Legacy slots are usable only as new offers, never as answers or start operations. */
    fun legacy(intent: Intent, input: InputSnapshot, text: String): TripEvent.Offer? = runCatching {
        require(input.stamp.identity == null && intent.domain == "navigation")
        val fields = intent.slots
        fun string(key: String) = fields[key]?.value as? String
        require(fields.keys.none { it in setOf("taskId", "taskRevision", "interactionId", "candidateId") })
        require(fields["navigationOperation"] == null || string("navigationOperation") == "start_new")
        val purpose = when {
            text.contains("看看") || text.contains("预览") -> Purpose.PREVIEW
            text.startsWith("找") || text.startsWith("查") || text.startsWith("搜") -> Purpose.SEARCH
            Regex("^(请)?(导航|带我去|先去|去|开车去)").containsMatchIn(text) -> Purpose.NAVIGATE
            else -> return null
        }
        // Legacy has no hard requirement field. Never silently weaken a constraint.
        require(!Regex("(不要|别|不走|避开|必须|只走|充电|营业|无障碍)").containsMatchIn(text))
        val preference = string("routePreviewPreference")
        if (preference != null) require(purpose == Purpose.PREVIEW)
        if ("少走高速" in text) require(preference == "AVOID_HIGHWAYS")
        val routing = if (preference == null || preference == "DEFAULT") emptySet() else setOf(Routing.valueOf(preference))
        val allowed = setOf("navigationOperation", "routePreviewPreference", "taskDialogVersion")
        fun choices(json: String, prefix: String, requireIds: Boolean = false) =
            JsonParser.parseString(json).asJsonArray.mapIndexed { index, element ->
                val point = element.asJsonObject
                require(point["poiname"].asJsonPrimitive.isString)
                require(point["lat"].asJsonPrimitive.isNumber && point["lon"].asJsonPrimitive.isNumber)
                require(!point.has("crs") || point["crs"].asString == "GCJ02")
                val id = point["candidateId"]?.asString
                require(!requireIds || !id.isNullOrBlank())
                Place(id ?: "$prefix-$index", point["poiname"].asString,
                    Point(point["lat"].asDouble, point["lon"].asDouble, Crs.GCJ02),
                    evidenceRef = "legacy-$prefix-$index")
            }
        val stops = when (intent.intent) {
            "choose_destination" -> {
                require(intent.source == "navigation.dialog")
                require(fields.keys.all { it in allowed + setOf("query", "selectionId", "candidates") })
                val id = requireNotNull(string("selectionId"))
                val values = choices(requireNotNull(string("candidates")), id, requireIds = true)
                require(values.isNotEmpty())
                listOf(Stop(id, requireNotNull(string("query")), values))
            }
            "draft_trip" -> {
                require(intent.source == "navigation.resolve.multi_stop")
                require(fields.keys.all { it in allowed + "stops" })
                JsonParser.parseString(requireNotNull(string("stops"))).asJsonArray.mapIndexed { index, element ->
                    val item = element.asJsonObject
                    val id = "stop-$index"
                    val query = item["query"].asString
                    if (item.has("savedPlace")) {
                        require(!item.has("candidates"))
                        saved(id, item["savedPlace"].asString).copy(query = query)
                    } else Stop(id, query, choices(item["candidates"].toString(), id))
                }
            }
            "navigate" -> {
                // Old text requests have no taskDialogVersion, so the first reply may omit start_new.
                require(intent.source == "navigation.dialog")
                require(fields.keys.all { it in allowed + setOf("poiname", "lat", "lon", "waypoints") })
                val waypoints = if ("waypoints" in fields)
                    choices(requireNotNull(string("waypoints")), "via").also { require(it.isNotEmpty()) }
                else emptyList()
                val destination = Place("destination", requireNotNull(string("poiname")),
                    Point((fields["lat"]!!.value as Number).toDouble(), (fields["lon"]!!.value as Number).toDouble(),
                        Crs.GCJ02), evidenceRef = "legacy-destination")
                (waypoints + destination).mapIndexed { i, place -> Stop("stop-$i", place.name, listOf(place)) }
            }
            else -> return null
        }
        require(stops.isNotEmpty())
        if (stops.size > 1) {
            var offset = 0
            for (stop in stops) {
                val start = text.indexOf(stop.query, offset)
                require(start >= 0)
                offset = start + stop.query.length
            }
        } else require(!Regex("(再去|途经|最后到)").containsMatchIn(text))
        TripEvent.Offer(Trip(purpose, stops, routing))
    }.getOrNull()
}
