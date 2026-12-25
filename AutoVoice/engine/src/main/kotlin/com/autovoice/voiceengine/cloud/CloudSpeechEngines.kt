package com.autovoice.voiceengine.cloud

import com.autovoice.common.api.SpeechAsrListener
import com.autovoice.common.api.SpeechCommunication
import com.autovoice.common.api.SpeechNluListener
import com.autovoice.common.api.SpeechSubscription
import com.autovoice.voicecore.AsrEngine
import com.autovoice.voicecore.AsrResult
import com.autovoice.voicecore.AsrSink
import com.autovoice.voicecore.DecisionEntry
import com.autovoice.voicecore.NluEngine
import com.autovoice.voicecore.Reply
import com.autovoice.voiceengine.CloudTextNluEngine
import com.autovoice.voiceengine.api.arbiter.DecisionSink
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.SendChannel

class CloudAsrEngine(
    private val communication: SpeechCommunication,
    private val onAsrResult: (String, Boolean, String) -> Unit,
    private val onAsrTurnEstablished: (String) -> Unit,
) : AsrEngine, SpeechAsrListener {
    private val turnSinks = ConcurrentHashMap<String, AsrSink>()

    fun register(): SpeechSubscription = communication.subscribeAsr(this)

    /** The NLU engine sends the shared request after ASR has installed its sink. */
    override fun recognize(turnId: String, segment: ByteArray, sink: AsrSink): AsrResult? {
        if (turnId.isNotBlank()) turnSinks[turnId] = sink
        return null
    }

    fun release(turnId: String) {
        turnSinks.remove(turnId)
    }

    fun close() = turnSinks.clear()

    override fun onTurnEstablished(turnId: String) {
        val sink = turnSinks[turnId]
        if (sink != null) sink.onTurnEstablished() else onAsrTurnEstablished(turnId)
    }

    override fun onTranscript(text: String, isFinal: Boolean, turnId: String) {
        val sink = turnSinks[turnId]
        if (sink != null) sink.onTranscript(AsrResult(text, isFinal))
        else onAsrResult(text, isFinal, turnId)
    }
}

class CloudNluEngine(
    private val communication: SpeechCommunication,
    private val sink: DecisionSink,
    private val pendingSignals: SendChannel<Unit>,
    private val onPendingReceived: (String) -> Unit,
    private val onReplyText: (String, Boolean, String) -> Unit,
) : NluEngine<Reply>, CloudTextNluEngine, SpeechNluListener {
    override suspend fun understand(turnId: String, text: String): Reply = communication.requestText(turnId, text)

    fun register(): SpeechSubscription = communication.subscribeNlu(this)

    override suspend fun understand(turnId: String, segment: ByteArray, asr: AsrResult?): Reply =
        communication.requestAudio(segment, turnId)

    override fun onDecision(entry: DecisionEntry) = sink.onDecision(entry)

    override fun onPending(turnId: String) {
        pendingSignals.trySend(Unit)
        onPendingReceived(turnId)
    }

    override fun onReplyText(text: String, isFinal: Boolean, turnId: String) =
        onReplyText.invoke(text, isFinal, turnId)
}
