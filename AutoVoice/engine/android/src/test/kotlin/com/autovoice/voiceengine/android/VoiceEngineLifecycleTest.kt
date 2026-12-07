package com.autovoice.voiceengine.android

import com.autovoice.voiceengine.api.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class VoiceEngineLifecycleTest {
    private val config = EngineConfig.fromJson("""{"mode":"offline","cloud":{"enabled":false,"gatewayUrl":"","waitMs":10},"local":{"asr":"fake","nlu":"rules"}}""")

    @Test fun concurrentInitializeSharesResourcesAndReleaseDrainsListeners() = runBlocking {
        val opened = AtomicInteger()
        val runtime = Runtime()
        lateinit var change: (EngineAvailability) -> Unit
        lateinit var input: EngineEvents
        val engine = DefaultVoiceEngine { _, events, availability ->
            opened.incrementAndGet()
            input = events
            change = availability
            runtime
        }
        val states = CopyOnWriteArrayList<EngineLifecycle>()
        engine.registerInitializationListener { states += it.lifecycle }
        coroutineScope { repeat(4) { launch { engine.initialize(config) } } }
        assertEquals(1, opened.get())
        assertTrue(engine.isReady())
        val unavailable = CompletableDeferred<Unit>()
        engine.registerInitializationListener { if (!it.ready) unavailable.complete(Unit) }
        change(EngineAvailability(captureReady = false, localReady = true))
        withTimeout(5000) { unavailable.await() }
        assertFalse(engine.isReady())
        val calls = mutableListOf<String>()
        val registration = engine.registerRecognitionListener { calls.add("wake"); engine.startRecognition(1) }
        input.onWake(WakeEvent("hello", 1, "wake-1"))
        assertTrue(runtime.recognitionEnabled)
        registration.unregister()
        coroutineScope { repeat(3) { launch { engine.release() } } }
        input.onWake(WakeEvent("hello", 1, "wake-2"))
        assertEquals(listOf("wake"), calls)
        assertEquals(1, runtime.closes)
        assertEquals(EngineLifecycle.NEW, states.first())
        assertEquals(EngineLifecycle.RELEASED, states.last())
        assertFalse(engine.isReady())
        assertTrue(engine.startRecording() is EngineCommandResult.Rejected)
    }

    @Test fun releaseCancelsSuspendedInitialization() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Unit>()
        val engine = DefaultVoiceEngine { _, _, _ ->
            try { entered.complete(Unit); awaitCancellation() } finally { cleanup.complete(Unit) }
        }
        val initialization = launch { engine.initialize(config) }
        entered.await()
        withTimeout(5000) { engine.release() }
        initialization.join()
        assertTrue(cleanup.isCompleted)
        assertFalse(engine.isReady())
    }

    @Test fun slowListenerOverloadStopsCaptureAndAllowsCleanup() = runBlocking {
        val runtime = Runtime()
        lateinit var input: EngineEvents
        val engine = DefaultVoiceEngine { _, bridge, _ -> input = bridge; runtime }
        engine.initialize(config)
        val entered = CompletableDeferred<Unit>()
        val resume = java.util.concurrent.CountDownLatch(1)
        engine.registerRecognitionListener {
            entered.complete(Unit)
            resume.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        try {
            input.onAsrTurnEstablished("first", RecognitionSource.LOCAL)
            withTimeout(5000) { entered.await() }
            repeat(300) { input.onAsrTurnEstablished("turn-$it", RecognitionSource.LOCAL) }
        } finally { resume.countDown() }
        withTimeout(5000) { runtime.stopped.await() }
        assertFalse(engine.isReady())
        assertEquals(EngineCommandResult.Accepted, engine.stopRecording())
        engine.release()
    }

    private class Runtime : EngineRuntime {
        val stopped = CompletableDeferred<Unit>()
        var closes = 0
        override val availability = EngineAvailability(captureReady = true, localReady = true)
        override val captureState = MutableStateFlow(CaptureState())
        override var recognitionEnabled = false
        override fun startRecording() = EngineCommandResult.Accepted
        override fun stopRecording() = EngineCommandResult.Accepted.also { stopped.complete(Unit) }
        override fun startRecognition(doa: Int) = EngineCommandResult.Accepted.also { recognitionEnabled = true }
        override fun stopRecognition(doa: Int) = EngineCommandResult.Accepted.also { recognitionEnabled = false }
        override fun submitText(requestId: String, text: String) = TextSubmission.NO_ROUTE
        override fun finalizeTextInput(requestId: String) = false
        override fun confirmTurn(recordId: String) = Unit
        override fun releaseReplyText(recordId: String) = Unit
        override fun startManualInput(doa: Int) = Unit
        override fun finishManualInput() = Unit
        override fun cancelManualInput() = Unit
        override fun setRoute(route: MicrophoneRoute) = Unit
        override fun setRealtimeInput(enabled: Boolean, doa: Int) = false
        override fun setPlaybackSpeaking(speaking: Boolean) = Unit
        override fun permissionChanged(granted: Boolean) = Unit
        override fun setWeakNetwork(enabled: Boolean) = Unit
        override fun onForeground() = Unit
        override fun isCurrentRealtimeOutput(generation: Long) = false
        override fun close() { closes++ }
    }
}
