package com.autovoice.voiceengine.cloud

import com.autovoice.common.api.SpeechUpload
import com.autovoice.voicecore.AsrResult
import com.autovoice.voicecore.AsrSink
import com.autovoice.voicecore.Reply
import com.autovoice.voiceengine.AsrModule
import com.autovoice.voiceengine.NluModule
import com.autovoice.voiceengine.RecognitionGate
import com.autovoice.voiceengine.request.StreamingCloudRunner

/** Coordinates ASR input identity and release with the semantic request sharing its upload. */
class CloudSpeechRoute(
    private val asr: AsrModule,
    private val nlu: NluModule,
    private val gate: RecognitionGate,
    private val upload: SpeechUpload,
    private val onAsrResult: (String, Boolean, String) -> Unit,
    private val onTurnEstablished: (String) -> Unit,
) : StreamingCloudRunner {
    override fun beginStreamingTurn(utteranceId: String, doa: Int) {
        val permit = gate.admitInput(doa) ?: return
        if (utteranceId.isBlank()) return
        asr.recognizeCloud(utteranceId, byteArrayOf(), asrSink(utteranceId))
        upload.beginStreamingTurn(utteranceId) { gate.accepts(permit) }
    }

    override fun appendStreamingAudio(pcm: ByteArray) = upload.appendStreamingAudio(pcm)
    override fun finishStreamingTurn(utteranceId: String) = upload.finishStreamingTurn(utteranceId)
    override fun commitStreamingTurn(utteranceId: String) = upload.commitStreamingTurn(utteranceId)

    override fun cancelStreamingTurn(utteranceId: String) {
        upload.cancelStreamingTurn(utteranceId)
        asr.releaseCloud(utteranceId)
    }

    override fun stopUnfinalizedStreamingTurn(utteranceId: String) {
        if (!upload.isInputFinalized(utteranceId)) cancelStreamingTurn(utteranceId)
    }

    suspend fun run(segment: ByteArray, utteranceId: String): Reply {
        asr.recognizeCloud(utteranceId, segment, asrSink(utteranceId))
        return try {
            nlu.understandCloud(utteranceId, segment, null)
        } finally {
            asr.releaseCloud(utteranceId)
        }
    }

    private fun asrSink(turnId: String): AsrSink = object : AsrSink {
        override fun onTranscript(result: AsrResult) = onAsrResult(result.text, result.isFinal, turnId)
        override fun onTurnEstablished() = onTurnEstablished(turnId)
    }
}
