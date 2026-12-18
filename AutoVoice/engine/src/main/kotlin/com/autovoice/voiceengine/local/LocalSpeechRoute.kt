package com.autovoice.voiceengine.local

import com.autovoice.voicecore.AsrResult
import com.autovoice.safety.ContentRules
import com.autovoice.voicecore.AsrSink
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.NluResult
import com.autovoice.voicecore.session.LocalChainRunner
import com.autovoice.voiceengine.AsrModule
import com.autovoice.voiceengine.NluModule
import kotlinx.coroutines.CancellationException

/** Engine-owned local route. ASR is observable before NLU, while only NLU enters arbitration. */
class LocalSpeechRoute(
    private val asr: AsrModule,
    private val nlu: NluModule,
    private val onRecognized: (String, AsrResult) -> Unit = { _, _ -> },
    private val onTurnEstablished: (String) -> Unit = {},
    private val onResult: (String, NluResult, Long) -> Unit = { _, _, _ -> },
    private val onFailure: (String, Throwable, Long) -> Unit = { _, _, _ -> },
    private val clockMs: () -> Long = System::currentTimeMillis,
) : LocalChainRunner {
    override suspend fun run(segment: ByteArray): NluResult = run(segment, "")

    override suspend fun run(segment: ByteArray, utteranceId: String): NluResult {
        val startedAtMs = clockMs()
        return try {
            var deniedText: String? = null
            val sink = object : AsrSink {
                private var last: AsrResult? = null
                override fun onTurnEstablished() = onTurnEstablished(utteranceId)

                @Synchronized
                override fun onTranscript(result: AsrResult) {
                    if (result.text.isBlank() || last?.isFinal == true || last == result) return
                    last = result
                    if (ContentRules.classify(result.text) != null) {
                        if (result.isFinal) deniedText = result.text
                        return
                    }
                    onRecognized(utteranceId, result)
                }
            }
            val asrResult = asr.recognizeLocal(utteranceId, segment, sink)
            asrResult?.let(sink::onTranscript)
            val candidate = nlu.understandLocal(utteranceId, segment, asrResult)
            // A denied transcript may still resolve to a fixed command. Keep it off callbacks.
            deniedText?.let { return candidate.copy(recognizedText = it) }
            candidate.also { result ->
                if (ContentRules.classify(result.recognizedText) == null)
                    onResult(utteranceId, result, clockMs() - startedAtMs)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            onFailure(utteranceId, error, clockMs() - startedAtMs)
            NluResult(Intent.unknown("vehicle"))
        }
    }
}
