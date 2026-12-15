package com.autovoice.common

import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.gatewayclient.NavigationProposalWire
import com.autovoice.protocol.navigation.NavigationWire
import com.autovoice.voicecore.session.CloudRequestFailedException

data class GatewayNavigationContext(
    val taskId: String,
    val revision: Long,
    val interactionId: String,
    val selectionId: String,
    val active: Boolean,
)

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
) {
    companion object {
        const val TEXT_RECOGNITION_CAPABILITY = "text_recognition_v1"
    }
    private var segmentBytes = 0L

    fun capture(turnId: String): NavigationWire.Reference? = captureNavigation?.invoke(turnId)

    private fun sendInput(type: String, payload: MutableMap<String, Any?>, proposal: NavigationWire.Reference?) {
        if (!channel.supportsCapability(NavigationWire.CAPABILITY)) {
            channel.send(type, payload)
            return
        }
        if (proposal == null || proposal.turnId() != payload["utteranceId"]) {
            throw CloudRequestFailedException("Invalid navigation turn")
        }
        payload.remove("taskDialogVersion")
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
        channel.sendEncoded(message)
    }

    fun navigationSelection(sessionId: String, context: GatewayNavigationContext) = channel.send(
        "navigation_selection_start",
        mapOf(
            "sessionId" to sessionId,
            "selectionId" to context.selectionId,
            "taskId" to context.taskId,
            "taskRevision" to context.revision,
            "interactionId" to context.interactionId,
            "active" to context.active,
        ),
    )

    fun audioStart(
        sessionId: String,
        segmentId: String? = null,
        utteranceId: String? = null,
        latitude: Double? = null,
        longitude: Double? = null,
        attempt: Int = 0,
        navigationContext: GatewayNavigationContext? = null,
        proposal: NavigationWire.Reference? = utteranceId?.let(::capture),
    ) {
        val payload = linkedMapOf<String, Any?>(
            "sessionId" to sessionId,
            "sampleRate" to sampleRate,
            "channels" to channels,
            "encoding" to encoding,
            "attempt" to attempt,
            // Presence tells a new server not to reuse server-side dialogue state after reconnect.
            // Old clients omit this field and keep the legacy selectionId-only behaviour.
            "taskDialogVersion" to 1,
        )
        segmentId?.let { payload["segmentId"] = it }
        utteranceId?.let { payload["utteranceId"] = it }
        if (latitude != null && longitude != null) {
            payload["latitude"] = latitude
            payload["longitude"] = longitude
        }
        navigationContext?.let {
            payload["navigationSelectionId"] = it.selectionId
            payload["navigationTaskId"] = it.taskId
            payload["navigationTaskRevision"] = it.revision
            payload["navigationInteractionId"] = it.interactionId
        }
        sendInput("audio_start", payload, proposal)
        segmentBytes = 0
    }

    fun audioChunk(pcm: ByteArray) {
        channel.send(pcm)
        segmentBytes += pcm.size
    }

    fun audioEnd(sessionId: String) = channel.send(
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
        proposal: NavigationWire.Reference? = capture(requestId),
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
            proposal,
        )
    }

    fun chatStart(sessionId: String, chatId: String) = channel.send(
        "chat_start", mapOf("sessionId" to sessionId, "chatId" to chatId),
    )
    fun chatAudio(pcm: ByteArray) = channel.send(pcm)
    fun chatFinish(sessionId: String, chatId: String?) = channel.send(
        "chat_finish", mapOf("sessionId" to sessionId) +
            (chatId?.let { mapOf("chatId" to it) } ?: emptyMap()),
    )

    fun cancelTurn(segmentId: String, reason: String = "device_local_won") = channel.send(
        "cancel_turn",
        mapOf("segmentId" to segmentId, "reason" to reason),
    )

    fun commitTurn(segmentId: String, utteranceId: String) {
        require(segmentId.isNotBlank() && utteranceId.isNotBlank())
        channel.send("turn_commit", mapOf("segmentId" to segmentId, "utteranceId" to utteranceId))
    }

    fun newsStart(segmentId: String, utteranceId: String) {
        check(channel.supportsCapability("news_stream_v1") && channel.supportsCapability("markdown_reply"))
        channel.send("news_start", mapOf("segmentId" to segmentId, "utteranceId" to utteranceId))
    }

    fun travelStart(segmentId: String, utteranceId: String) {
        require(segmentId.isNotBlank() && utteranceId.isNotBlank())
        channel.send("travel_start", mapOf("segmentId" to segmentId, "utteranceId" to utteranceId))
    }

    val supportsPcmTts: Boolean get() = channel.supportsCapability("tts_pcm_v1")

    fun tts(text: String, segmentId: String? = null, utteranceId: String? = null, stream: Boolean = false) {
        val payload = linkedMapOf<String, Any?>("text" to text)
        if (stream) payload["stream"] = true
        segmentId?.let { payload["segmentId"] = it }
        utteranceId?.let { payload["utteranceId"] = it }
        channel.send("tts_request", payload)
    }
}
