package com.autovoice.common

import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.gatewayclient.NavigationProposalWire
import com.autovoice.protocol.navigation.NavigationWire
import com.autovoice.voicecore.session.CloudRequestFailedException
import com.google.gson.Gson
import com.google.gson.JsonObject

/** Immutable position captured once per utterance, before waiting for the socket. */
class SpeechPosition(val latitude: Double, val longitude: Double, val gps: GpsFix? = null) {
    class GpsFix(val capturedAtEpochMs: Long, val ageMs: Long, val accuracyMeters: Float)

    internal fun context() = gps?.let {
        mapOf("version" to 1, "coordinateSystem" to "WGS84", "source" to "cached",
            "latitude" to latitude, "longitude" to longitude, "capturedAtEpochMs" to it.capturedAtEpochMs,
            "ageMs" to it.ageMs, "accuracyMeters" to it.accuracyMeters)
    }
}

/**
 * AutoVoice protocol commands over a transport-only [GatewayClient].
 *
 * Audio lifecycle, chat, TTS and turn control are business protocol concerns. Keeping them here
 * prevents the WebSocket channel from acquiring speech-domain state or APIs.
 */
class GatewayProtocolSender(
    private val channel: GatewayClient,
    private val sampleRate: Int = 16_000,
    private val channels: Int = 1,
    private val encoding: String = "pcm_s16le",
    private val captureNavigation: ((String) -> NavigationWire.Reference)? = null,
    private val captureContext: ((String) -> Map<String, Any>?)? = null,
) {
    companion object {
        const val TEXT_RECOGNITION_CAPABILITY = "text_recognition_v1"
        private const val IDLE_TARGET_BYTES = 300
        private const val ACTIVE_TARGET_BYTES = 2048
        private const val MAX_CONTEXT_BYTES = 4096
        private val gson = Gson()
    }
    private var segmentBytes = 0L

    class TurnSnapshot internal constructor(
        internal val navigation: NavigationWire.Reference?,
        internal val context: JsonObject?,
    )

    /** Detach nested provider data before waiting for the socket or the upload lock. */
    fun capture(turnId: String) = TurnSnapshot(
        captureNavigation?.invoke(turnId),
        captureContext?.invoke(turnId)?.let { freezeContext(turnId, it) },
    )

    private fun freezeContext(turnId: String, source: Map<String, Any>): JsonObject? {
        if (turnId.isBlank() || source["turnId"] != turnId ||
            source.keys.any { it !in setOf("turnId", "focus", "domains", "history") } ||
            source["focus"]?.let { it !is String } == true) return null
        val domains = source["domains"] as? Map<*, *> ?: return null
        if (domains.any { (name, fields) ->
                name !is String || fields !is Map<*, *> || fields.any { it.key !is String || it.value !is String }
            }) return null
        val history = source["history"] as? List<*> ?: return null
        if (history.any { it !is Map<*, *> || it.size != 2 || it["user"] !is String || it["assistant"] !is String }) {
            return null
        }
        val frozen = gson.toJsonTree(source).asJsonObject
        val exchanges = frozen.getAsJsonArray("history")
        // Drop complete old exchanges first. Preserve the newest pair within the hard limit.
        val target = if (domains.isEmpty()) IDLE_TARGET_BYTES else ACTIVE_TARGET_BYTES
        while (true) {
            val size = gson.toJson(frozen).toByteArray(Charsets.UTF_8).size
            if (size <= target || (exchanges.size() <= 1 && size <= MAX_CONTEXT_BYTES)) break
            if (exchanges.size() == 0 || (exchanges.size() == 1 && domains.isEmpty())) return null
            exchanges.remove(0)
        }
        return frozen
    }

    private fun sendInput(type: String, payload: MutableMap<String, Any?>, snapshot: TurnSnapshot?, epoch: Long) {
        if (channel.supportsCapability(GatewayClient.TURN_CONTEXT_CAPABILITY)) {
            snapshot?.context?.let { context ->
                if (context["turnId"].asString == payload["utteranceId"]) payload["turnContext"] = context
            }
        }
        if (!channel.supportsCapability(NavigationWire.CAPABILITY)) {
            channel.sendAt(epoch, type, payload)
            return
        }
        val proposal = snapshot?.navigation
        if (proposal == null || proposal.turnId() != payload["utteranceId"]) {
            throw CloudRequestFailedException("Invalid navigation turn")
        }
        payload["navigationContext"] = buildMap<String, Any?> {
            put("turnId", proposal.turnId())
            put("base", proposal.base())
            proposal.expectationId()?.let { put("expectationId", it) }
        }
        val message = try {
            NavigationProposalWire.encode(type, payload)
        } catch (_: IllegalArgumentException) {
            throw CloudRequestFailedException("Invalid navigation context")
        }
        channel.sendEncoded(message, epoch)
    }

    fun audioStart(
        sessionId: String,
        segmentId: String? = null,
        utteranceId: String? = null,
        latitude: Double? = null,
        longitude: Double? = null,
        attempt: Int = 0,
        proposal: TurnSnapshot? = utteranceId?.let(::capture),
        position: SpeechPosition? = null,
        epoch: Long = channel.requireEpoch(),
    ) {
        val payload = linkedMapOf<String, Any?>(
            "sessionId" to sessionId,
            "sampleRate" to sampleRate,
            "channels" to channels,
            "encoding" to encoding,
            "attempt" to attempt,
        )
        segmentId?.let { payload["segmentId"] = it }
        utteranceId?.let { payload["utteranceId"] = it }
        if (position != null) {
            payload["latitude"] = position.latitude
            payload["longitude"] = position.longitude
            position.context()?.let { payload["locationContext"] = it }
        } else if (latitude != null && longitude != null) {
            payload["latitude"] = latitude
            payload["longitude"] = longitude
        }
        sendInput("audio_start", payload, proposal, epoch)
        segmentBytes = 0
    }

    fun audioChunk(pcm: ByteArray, epoch: Long = channel.requireEpoch()) {
        channel.sendAt(epoch, pcm)
        segmentBytes += pcm.size
    }

    fun audioEnd(sessionId: String, epoch: Long = channel.requireEpoch()) = channel.sendAt(epoch,
        "audio_end",
        mapOf("sessionId" to sessionId, "durationMs" to segmentBytes * 1000 / (2L * sampleRate)),
    )

    /** Explicit text input; this is a protocol command, not a WebSocket transport concern. */
    fun textRequest(
        sessionId: String,
        requestId: String,
        utteranceId: String,
        segmentId: String,
        text: String,
        language: String,
        proposal: TurnSnapshot? = capture(utteranceId),
        epoch: Long = channel.requireEpoch(),
    ) {
        check(channel.supportsCapability(TEXT_RECOGNITION_CAPABILITY)) {
            "UNSUPPORTED_CAPABILITY: text input is unavailable on this connection"
        }
        require(sessionId.isNotBlank() && requestId.isNotBlank() && utteranceId.isNotBlank() &&
            segmentId.isNotBlank() && text.isNotBlank() && language.isNotBlank())
        sendInput(
            "text_request",
            mutableMapOf(
                "sessionId" to sessionId,
                "requestId" to requestId,
                "utteranceId" to utteranceId,
                "segmentId" to segmentId,
                "text" to text,
                "language" to language,
                "inputSource" to "text",
                "contextVersion" to 1,
                "context" to emptyMap<String, Any>(),
            ),
            proposal, epoch,
        )
    }

    fun chatStart(sessionId: String, chatId: String, epoch: Long = channel.requireEpoch()) = channel.sendAt(epoch,
        "chat_start", mapOf("sessionId" to sessionId, "chatId" to chatId),
    )
    fun chatAudio(pcm: ByteArray, epoch: Long = channel.requireEpoch()) = channel.sendAt(epoch, pcm)
    fun chatFinish(sessionId: String, chatId: String?, epoch: Long = channel.requireEpoch()) = channel.sendAt(epoch,
        "chat_finish", mapOf("sessionId" to sessionId) +
            (chatId?.let { mapOf("chatId" to it) } ?: emptyMap()),
    )

    fun cancelTurn(segmentId: String, reason: String = "device_local_won", epoch: Long = channel.requireEpoch()) = channel.sendAt(epoch,
        "cancel_turn",
        mapOf("segmentId" to segmentId, "reason" to reason),
    )

    fun commitTurn(segmentId: String, utteranceId: String, epoch: Long = channel.requireEpoch()) {
        require(segmentId.isNotBlank() && utteranceId.isNotBlank())
        channel.sendAt(epoch, "turn_commit", mapOf("segmentId" to segmentId, "utteranceId" to utteranceId))
    }

    fun newsStart(segmentId: String, utteranceId: String, epoch: Long = channel.requireEpoch()) {
        check(channel.supportsCapability("news_stream_v1") && channel.supportsCapability("markdown_reply"))
        channel.sendAt(epoch, "news_start", mapOf("segmentId" to segmentId, "utteranceId" to utteranceId))
    }

    fun travelStart(segmentId: String, utteranceId: String, epoch: Long = channel.requireEpoch()) {
        require(segmentId.isNotBlank() && utteranceId.isNotBlank())
        channel.sendAt(epoch, "travel_start", mapOf("segmentId" to segmentId, "utteranceId" to utteranceId))
    }

    val supportsPcmTts: Boolean get() = channel.supportsCapability("tts_pcm_v1")

    fun tts(text: String, segmentId: String? = null, utteranceId: String? = null, stream: Boolean = false, epoch: Long = channel.requireEpoch()) {
        val payload = linkedMapOf<String, Any?>("text" to text)
        if (stream) payload["stream"] = true
        segmentId?.let { payload["segmentId"] = it }
        utteranceId?.let { payload["utteranceId"] = it }
        channel.sendAt(epoch, "tts_request", payload)
    }

    /** Generic task context is optional per connection; callers may treat false as best effort. */
    fun publishTaskContext(
        sessionId: String,
        originRecordId: String,
        ver: Int,
        domain: String,
        context: Map<String, Any?>,
    ): Boolean {
        require(sessionId.isNotBlank() && originRecordId.isNotBlank() && ver > 0 && domain.isNotBlank())
        if (!channel.supportsCapability(GatewayClient.TASK_CONTEXT_CAPABILITY)) return false
        channel.send("context_publish", linkedMapOf(
            "sessionId" to sessionId,
            "originRecordId" to originRecordId,
            "ver" to ver,
            "domain" to domain,
            "context" to context,
        ))
        return true
    }

    fun closeTaskContext(
        sessionId: String,
        originRecordId: String,
        ver: Int,
        reason: String? = null,
    ): Boolean {
        require(sessionId.isNotBlank() && originRecordId.isNotBlank() && ver > 0)
        if (!channel.supportsCapability(GatewayClient.TASK_CONTEXT_CAPABILITY)) return false
        val payload = linkedMapOf<String, Any?>(
            "sessionId" to sessionId,
            "originRecordId" to originRecordId,
            "ver" to ver,
        )
        if (!reason.isNullOrBlank()) payload["reason"] = reason
        channel.send("context_close", payload)
        return true
    }
}
