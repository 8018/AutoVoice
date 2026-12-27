package com.autovoice.voiceengine.android

import com.autovoice.common.api.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

internal class FakeLeaseFactory : RecognitionLeaseFactory {
    val leases = CopyOnWriteArrayList<FakeLease>()
    override fun acquire() = FakeLease().also(leases::add)
}

internal open class FakeLease : RecognitionLease, SpeechCommunication, SpeechUpload {
    val closes = AtomicInteger()
    var observer: RecognitionLeaseListener? = null
    var onReady: suspend () -> Unit = {}
    override val communication get() = this
    override val upload get() = this
    override fun observe(listener: RecognitionLeaseListener) { observer = listener }
    override suspend fun ensureReady() = onReady()
    override fun close() { closes.incrementAndGet(); observer = null }
    override fun subscribeAsr(listener: SpeechAsrListener) = SpeechSubscription {}
    override fun subscribeNlu(listener: SpeechNluListener) = SpeechSubscription {}
    override suspend fun requestText(turnId: String, text: String) = error("unexpected text request")
    override suspend fun requestAudio(segment: ByteArray, turnId: String) = error("unexpected audio request")
    override fun beginStreamingTurn(utteranceId: String, inputAllowed: () -> Boolean) = Unit
    override fun appendStreamingAudio(pcm: ByteArray) = Unit
    override fun finishStreamingTurn(utteranceId: String, submitted: () -> Boolean) = Unit
    override fun cancelStreamingTurn(utteranceId: String) = Unit
    override fun commitStreamingTurn(utteranceId: String) = Unit
    override fun isInputFinalized(utteranceId: String) = false
    override suspend fun startRealtimeChat(onFailure: () -> Unit, onSpeech: () -> Unit) = Unit
    override fun appendRealtimeAudio(pcm: ByteArray) = Unit
    override fun finishRealtimeChat() = Unit
    override fun isCurrentRealtimeOutput(generation: Long) = false
}

internal class RecordingTelemetry : EngineTelemetry {
    data class Event(val id: String, val stage: String, val level: String, val payload: Map<String, Any?>)
    val events = CopyOnWriteArrayList<Event>()
    private val open = linkedSetOf<String>()
    @Volatile private var current = ""
    @Synchronized override fun begin(utteranceId: String, entryType: String) {
        open += utteranceId
        current = utteranceId
        events += Event(utteranceId, "begin", "", mapOf("entryType" to entryType))
    }
    override fun record(stage: String, level: String, payload: Map<String, Any?>) =
        recordFor(current, stage, level, payload)
    override fun recordFor(utteranceId: String, stage: String, level: String, payload: Map<String, Any?>) {
        events += Event(utteranceId, stage, level, payload)
    }
    @Synchronized override fun end(utteranceId: String, reason: String?) {
        if (!open.remove(utteranceId)) return
        recordFor(utteranceId, "end", "", mapOf("reason" to reason))
        if (current == utteranceId) current = open.lastOrNull().orEmpty()
    }
    @Synchronized fun finishOpenRounds(reason: String) {
        open.toList().forEach { end(it, reason) }
    }
    override fun uploadAudio(utteranceId: String, pcm: ByteArray) = recordFor(utteranceId, "audio", "", emptyMap())
    fun round(): List<Event> {
        val end = events.first { it.stage == "end" }
        return events.takeWhile { it !== end }.filter { it.id == end.id }
    }
}
