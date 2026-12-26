package com.autovoice.common

import com.autovoice.common.api.ContentFrame
import com.autovoice.common.api.ContentOperation
import com.autovoice.common.api.GatewayTransportException
import com.autovoice.common.api.PcmEvent
import com.autovoice.voicecore.GatewayMessage
import java.util.Base64

internal fun GatewayMessage.contentFrame(): ContentFrame? {
    fun string(key: String) = payload[key]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    val turn = string("utteranceId") ?: return null
    val segment = string("segmentId") ?: return null
    when (type) {
        "news_stream" -> {
            if (payload.has("conversationId") && !payload["conversationId"].isJsonNull) return null
            if (segment.startsWith("text-") && string("requestId") != turn) return null
        }
        "document_stream" -> if (string("format") != "text/markdown") return null
        else -> return null
    }
    val operation = when (string("operation")) {
        "start" -> ContentOperation.START
        "delta" -> ContentOperation.DELTA
        "complete" -> ContentOperation.COMPLETE
        "error" -> ContentOperation.ERROR
        else -> ContentOperation.INVALID
    }
    return ContentFrame(connectionEpoch, turn, segment, operation, string("text").orEmpty(),
        string("speakText"), payload["seq"]?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull() ?: -1)
}

internal fun GatewayMessage.pcmEvent(id: String): PcmEvent? {
    val p = payload
    if (p["segmentId"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString != id) return null
    return try {
        require(type == "tts_response" && p["mime"]?.asString == "audio/pcm")
        val seq = requireNotNull(p["seq"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?.asString?.toIntOrNull())
        val encoded = requireNotNull(p["dataBase64"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString)
        val last = requireNotNull(p["last"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean)
        if (last) {
            require(encoded.isEmpty())
            PcmEvent.End(connectionEpoch, id, seq)
        } else {
            require(encoded.length in 1..21848)
            val bytes = Base64.getDecoder().decode(encoded)
            require(bytes.size in 2..16384 && bytes.size % 2 == 0)
            PcmEvent.Samples(connectionEpoch, id, seq, bytes)
        }
    } catch (invalid: RuntimeException) {
        PcmEvent.Failure(connectionEpoch, id, GatewayTransportException("语音合成失败，请查看文字回复", invalid))
    }
}
