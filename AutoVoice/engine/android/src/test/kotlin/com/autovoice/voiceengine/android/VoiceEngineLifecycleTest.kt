package com.autovoice.voiceengine.android

import com.autovoice.voiceengine.api.*
import android.content.ContextWrapper
import com.autovoice.engine.channels.*
import com.autovoice.common.api.EngineTelemetry
import com.autovoice.common.api.RecognitionLeaseFactory
import com.autovoice.common.api.SpeechNluListener
import com.autovoice.voicecore.AsrEngine
import com.autovoice.voicecore.health.*
import com.autovoice.voiceengine.local.TextRuleNluEngine
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class VoiceEngineLifecycleTest {
    @Test fun platformPortsAcceptOnlyInterfacesForCommunicationAndTelemetry() {
        assertEquals(setOf("acquire"), RecognitionLeaseFactory::class.java.declaredMethods.map { it.name }.toSet())
        assertEquals(setOf("begin", "record", "recordFor", "end", "uploadAudio"),
            EngineTelemetry::class.java.declaredMethods.map { it.name }.toSet())
        for (name in listOf("gateway", "telemetry")) {
            val type = EnginePlatformPorts::class.java.getDeclaredField(name).type
            assertTrue(type.isInterface, "$name requires concrete ${type.name}")
            assertEquals("com.autovoice.common.api", type.packageName)
        }
    }

    private val config = EngineConfig.fromJson("""{"mode":"offline","cloud":{"enabled":false,"gatewayUrl":"","waitMs":10},"local":{"asr":"fake","nlu":"rules"}}""")

    @Test fun leaseIsAcquiredAndClosedOncePerGenerationIncludingFailedAssembly() = runBlocking {
        val factory = FakeLeaseFactory()
        val selected = SelectedSpeechChannel.create()
        val cfg = EngineConfig.fromJson(File("../../app/src/${selected.id}/assets/demo-offline.json").readText())
        val channel = object : SpeechChannel by selected {
            override fun createLocalEngines(context: android.content.Context, config: EngineConfig, scope: CoroutineScope) =
                LocalEngineAssembly(AsrEngine { _, _, _ -> null }, TextRuleNluEngine()) {}
        }
        val registry = ComponentStatusRegistry()
        for (fail in listOf(false, true, false)) {
            val reporting = ChannelComponentReporting(registry, channel.id, registry.beginGeneration(channel.id))
            reporting.registerDefaults()
            val ports = EnginePlatformPorts(factory, RecordingTelemetry(), reporting)
            val engine = DefaultVoiceEngine { config, events, changed ->
                VoiceEngineFactory.open(ContextWrapper(null), config, ports, events, changed, channel) { _, _ ->
                    if (fail) error("capture failed")
                    FakeCapture()
                }
            }
            try {
                coroutineScope {
                    repeat(4) { launch {
                        assertEquals(if (fail) EngineLifecycle.FAILED else EngineLifecycle.INITIALIZED,
                            engine.initialize(cfg).lifecycle)
                    } }
                }
                assertEquals(if (fail) 1 else 0, factory.leases.last().closes.get())
            } finally { coroutineScope { repeat(2) { launch { engine.release() } } } }
        }
        assertEquals(listOf(1, 1, 1), factory.leases.map { it.closes.get() })
    }

    @Test fun failedSubscriptionBeforeRuntimePublicationClosesLease() = runBlocking {
        val selected = SelectedSpeechChannel.create()
        val cfg = EngineConfig.fromJson(File("../../app/src/${selected.id}/assets/demo-full.json").readText())
        val registry = ComponentStatusRegistry()
        val reporting = ChannelComponentReporting(registry, selected.id, registry.beginGeneration(selected.id))
        reporting.registerDefaults()
        val broken = object : FakeLease() {
            override fun subscribeNlu(listener: SpeechNluListener) = error("subscription failed")
        }
        val ports = EnginePlatformPorts(RecognitionLeaseFactory { broken }, RecordingTelemetry(), reporting)
        val engine = DefaultVoiceEngine { config, events, changed ->
            VoiceEngineFactory.open(ContextWrapper(null), config, ports, events, changed, selected)
        }
        try {
            val result = engine.initialize(cfg)
            assertEquals(EngineLifecycle.FAILED, result.lifecycle)
            assertEquals("subscription failed", result.availability.issue)
            assertEquals(1, broken.closes.get())
        } finally { engine.release() }
        assertEquals(1, broken.closes.get())
    }

    @Test fun chatCommandPublishesLatestCaptureEvenWhenIoCollectorIsBehind() = runBlocking {
        val runtime = Runtime()
        val engine = DefaultVoiceEngine { _, _, _ -> runtime.resources }
        engine.initialize(config)
        try {
            repeat(50) {
                assertTrue(engine.setRealtimeInput(true, MONO_INPUT_ZONE))
                assertEquals(CaptureState(chatMode = true, recording = true), engine.captureState.value)
                assertTrue(engine.setRealtimeInput(false, MONO_INPUT_ZONE))
                assertEquals(CaptureState(), engine.captureState.value)
            }
            runtime.failedBeforeReturn = true
            assertTrue(engine.setRealtimeInput(true, MONO_INPUT_ZONE))
            assertEquals(CaptureState(), engine.captureState.value)
        } finally {
            engine.release()
        }
    }

    @Test fun concurrentInitializeSharesResourcesAndReleaseDrainsListeners() = runBlocking {
        val opened = AtomicInteger()
        val runtime = Runtime()
        lateinit var change: (EngineAvailability) -> Unit
        lateinit var input: EngineEvents
        val engine = DefaultVoiceEngine { _, events, availability ->
            opened.incrementAndGet()
            input = events
            change = availability
            runtime.resources
        }
        val states = CopyOnWriteArrayList<EngineLifecycle>()
        engine.registerInitializationListener { states += it.lifecycle }
        coroutineScope { repeat(4) { launch { engine.initialize(config) } } }
        assertEquals(1, opened.get())
        assertTrue(engine.isReady())
        var replayed: EngineInitSnapshot? = null
        engine.registerInitializationListener { replayed = it }.unregister()
        assertEquals(EngineLifecycle.INITIALIZED, replayed?.lifecycle)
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
        val engine = DefaultVoiceEngine { _, bridge, _ -> input = bridge; runtime.resources }
        engine.initialize(config)
        assertEquals(EngineCommandResult.Accepted, engine.startRecording())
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
        assertEquals(EngineCommandResult.AlreadyInState, engine.stopRecording())
        engine.release()
    }

    @Test fun releasingWaitsForInFlightCommandsAcrossViews() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        val runtime = Runtime(onForeground = {
            entered.complete(Unit)
            check(resume.await(5, TimeUnit.SECONDS))
        })
        val engine = DefaultVoiceEngine { _, _, _ -> runtime.resources }
        val bindings = EngineBindings(engine = engine, dialogue = engine, app = engine)
        assertFalse(bindings.engine is EngineDialoguePort)
        assertFalse(bindings.engine is EngineAppControl)
        assertFalse(bindings.dialogue is VoiceEngine)
        assertFalse(bindings.dialogue is EngineAppControl)
        assertFalse(bindings.app is VoiceEngine)
        assertFalse(bindings.app is EngineDialoguePort)
        val releasing = CompletableDeferred<Unit>()
        bindings.engine.registerInitializationListener {
            if (it.lifecycle == EngineLifecycle.RELEASING) releasing.complete(Unit)
        }
        bindings.engine.initialize(config)
        val foreground = launch(Dispatchers.Default) { bindings.app.onForeground() }
        try {
            withTimeout(5000) { entered.await() }
            val release = launch { bindings.engine.release() }
            withTimeout(5000) { releasing.await() }
            assertFalse(release.isCompleted)
            assertEquals(0, runtime.closes)
            assertTrue(bindings.dialogue.restartRecognitionForWake(MONO_INPUT_ZONE) is EngineCommandResult.Rejected)
            assertEquals(TextSubmission.NO_ROUTE, bindings.dialogue.reserveText("late", "hello"))
            assertFalse(bindings.app.setRealtimeInput(true, MONO_INPUT_ZONE))
            resume.countDown()
            foreground.join()
            withTimeout(5000) { release.join() }
            assertEquals(1, runtime.closes)
        } finally {
            resume.countDown()
            bindings.engine.release()
        }
    }

    @Test fun eventListenersReceiveOnlyNewEventsFromTheirOwnGeneration() = runBlocking {
        lateinit var oldEvents: EngineEvents
        val old = DefaultVoiceEngine { _, events, _ -> oldEvents = events; Runtime().resources }
        val oldGeneration = old.initialize(config).generation
        oldEvents.onReplyCaption("old", "before")
        oldEvents.onWake(WakeEvent("before", MONO_INPUT_ZONE, "before"))
        val observed = CopyOnWriteArrayList<String>()
        val recognition = old.registerRecognitionListener { observed += "recognition" }
        val semantic = old.registerSemanticListener { observed += "semantic" }
        oldEvents.onReplyCaption("old", "after")
        oldEvents.onWake(WakeEvent("after", MONO_INPUT_ZONE, "after"))
        assertEquals(listOf("semantic", "recognition"), observed)
        semantic.unregister()
        semantic.unregister()
        recognition.unregister()
        old.release()

        lateinit var newEvents: EngineEvents
        val next = DefaultVoiceEngine { _, events, _ -> newEvents = events; Runtime().resources }
        val received = CopyOnWriteArrayList<Long>()
        next.registerRecognitionListener { received += it.generation }
        next.registerSemanticListener { received += it.generation }
        val newGeneration = next.initialize(config).generation
        try {
            assertNotEquals(oldGeneration, newGeneration)
            oldEvents.onReplyCaption("late", "stale")
            oldEvents.onWake(WakeEvent("late", MONO_INPUT_ZONE, "late"))
            newEvents.onWake(WakeEvent("new", MONO_INPUT_ZONE, "new"))
            assertEquals(listOf(newGeneration), received)
            assertEquals(listOf("semantic", "recognition"), observed)
        } finally {
            next.release()
        }
    }

    private class Runtime(onForeground: () -> Unit = {}) : EngineDialogueControl, EngineTextControl {
        val stopped = CompletableDeferred<Unit>()
        var closes = 0
        var recognitionEnabled = false
        var failedBeforeReturn = false
        private val capture = FakeCapture()
        val resources = EngineRuntime(
            capture = object : EngineCapture by capture {
                override fun setRealtimeInput(enabled: Boolean, doa: Int): Boolean {
                    capture.captureState.value = CaptureState(chatMode = enabled)
                    capture.captureState.value = if (enabled && !failedBeforeReturn)
                        CaptureState(chatMode = true, recording = true) else CaptureState()
                    return true
                }
                override fun stopRecording() {
                    capture.stopRecording()
                    stopped.complete(Unit)
                }
            },
            dialogue = this,
            text = this,
            availability = { EngineAvailability(captureReady = true, localReady = true) },
            setWeakNetwork = {},
            warmUp = onForeground,
            isCurrentRealtimeOutput = { false },
            shutdown = { closes++ },
        )
        override fun startRecognition(doa: Int) = EngineCommandResult.Accepted.also { recognitionEnabled = true }
        override fun restartRecognitionForWake(doa: Int) = startRecognition(doa)
        override fun stopRecognition(doa: Int) = EngineCommandResult.Accepted.also { recognitionEnabled = false }
        override fun reserveText(requestId: String, text: String) = TextSubmission.NO_ROUTE
        override fun commitText(requestId: String) = false
        override fun cancelText(requestId: String) = false
        override fun confirmTurn(recordId: String) = Unit
        override fun releaseReplyText(recordId: String) = Unit
    }
}
