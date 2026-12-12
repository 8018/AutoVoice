package com.autovoice.voiceengine.android

import android.util.Log
import com.autovoice.voiceengine.api.*
import com.autovoice.voicecore.StreamingAudioReply
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/** A synchronous wake is a barrier: its listener may grant a permit for the following capture. */
internal class EngineEventDispatcher(val generation: Long, private val onOverload: () -> Unit) : EngineEvents, AutoCloseable {
    @Volatile private var thread: Thread? = null
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "VoiceEngine-events-$generation").also { thread = it; it.isDaemon = true }
    }
    private var sequence = 0L
    private val eventSlots = Semaphore(256)
    private val overloaded = AtomicBoolean()
    private val initListeners = mutableSetOf<Entry<InitializationListener>>()
    private val recognition = mutableSetOf<Entry<RecognitionListener>>()
    private val semantic = mutableSetOf<Entry<SemanticListener>>()
    @Volatile var snapshot = EngineInitSnapshot(generation, EngineLifecycle.NEW)
        private set
    private class Entry<T>(val listener: T)
    private fun <T> serial(block: () -> T): T {
        if (Thread.currentThread() === thread) return block()
        return try { executor.submit<T> { block() }.get() }
        catch (e: ExecutionException) { throw e.cause ?: e }
    }
    private fun safe(action: () -> Unit) {
        try { action() } catch (e: Exception) { Log.w("VoiceEngine", "Listener failed", e) }
    }
    private fun <T> subscribe(set: MutableSet<Entry<T>>, value: T, replay: () -> Unit = {}): Registration = serial {
        check(snapshot.lifecycle !in setOf(EngineLifecycle.RELEASING, EngineLifecycle.RELEASED))
        val entry = Entry(value)
        set.add(entry)
        safe(replay)
        Registration {
            if (!executor.isShutdown) try { serial { set.remove(entry) } } catch (_: java.util.concurrent.RejectedExecutionException) { }
        }
    }
    fun listen(listener: InitializationListener) = subscribe(initListeners, listener) { listener.onInitialization(snapshot) }
    fun listen(listener: RecognitionListener) = subscribe(recognition, listener)
    fun listen(listener: SemanticListener) = subscribe(semantic, listener)
    fun availability(value: EngineAvailability) {
        deliver { state(snapshot.copy(availability = value)) }
    }
    fun initialized(availability: () -> EngineAvailability) = serial {
        state(EngineInitSnapshot(generation, EngineLifecycle.INITIALIZED, availability()))
    }
    fun state(next: EngineInitSnapshot) = serial {
        if (next != snapshot) {
            snapshot = next
            initListeners.toList().forEach { if (it in initListeners) safe { it.listener.onInitialization(next) } }
        }
    }
    private fun deliver(barrier: Boolean = false, action: () -> Unit) {
        if (executor.isShutdown) return
        val guarded = { if (snapshot.lifecycle == EngineLifecycle.INITIALIZED) action() }
        try {
            if (overloaded.get()) return
            if (barrier) {
                serial(guarded)
            } else if (eventSlots.tryAcquire()) {
                executor.execute { try { guarded() } finally { eventSlots.release() } }
            } else if (overloaded.compareAndSet(false, true)) {
                executor.execute {
                    if (snapshot.lifecycle == EngineLifecycle.INITIALIZED) {
                        state(snapshot.copy(lifecycle = EngineLifecycle.FAILED,
                            availability = EngineAvailability(issue = "event_queue_overflow")))
                        onOverload()
                    }
                }
            }
        }
        catch (_: java.util.concurrent.RejectedExecutionException) { }
    }
    private fun recognize(value: RecognitionEvent) {
        val event = EngineEvent(generation, ++sequence, value)
        recognition.toList().forEach { if (it in recognition) safe { it.listener.onRecognition(event) } }
    }
    private fun publish(value: SemanticEvent) {
        val event = EngineEvent(generation, ++sequence, value)
        semantic.toList().forEach { if (it in semantic) safe { it.listener.onSemantic(event) } }
    }
    override fun onCapture(event: CaptureEvent) = deliver {
        recognize(RecognitionEvent.Audio(event))
    }
    override fun onWake(event: WakeEvent) = deliver(barrier = true) { recognize(RecognitionEvent.Wake(event)) }
    override fun onRecognized(event: AsrEvent) = deliver { recognize(RecognitionEvent.Transcript(event)) }
    override fun onAsrTurnEstablished(turnId: String, source: RecognitionSource) = deliver {
        recognize(RecognitionEvent.Established(turnId, source))
    }
    override fun onTurnUnrecognized(turnId: String): Boolean {
        deliver { recognize(RecognitionEvent.Unrecognized(turnId)) }
        return true
    }
    override fun onTurnResult(turnId: String, winner: EngineResult) = deliver {
        publish(SemanticEvent.Winner(turnId, winner))
    }
    override fun onAudioResult(turnId: String, winner: EngineResult, doa: Int) = deliver {
        publish(SemanticEvent.Winner(turnId, winner, doa))
    }
    override fun onReplyCaption(turnId: String, text: String) = deliver { publish(SemanticEvent.Caption(turnId, text)) }
    override fun setCloudPending(turnId: String, pending: Boolean) = deliver { publish(SemanticEvent.Pending(turnId, pending)) }
    override fun onTextFailure(turnId: String): Boolean {
        deliver { publish(SemanticEvent.TextFailure(turnId)) }
        return true
    }
    override fun onRealtimeSpeechStarted() = deliver { publish(SemanticEvent.RealtimeSpeechStarted) }
    override fun onRealtimeReply(generation: Long, responseId: String, reply: StreamingAudioReply) = deliver {
        publish(SemanticEvent.RealtimeReply(generation, responseId, reply))
    }
    override fun close() {
        serial { initListeners.clear(); recognition.clear(); semantic.clear() }
        executor.shutdown()
    }
}
