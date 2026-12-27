package com.autovoice.voiceengine.android

import com.autovoice.common.api.CloudConnectionOutcome
import com.autovoice.common.api.CloudConnectionDiagnostic
import com.autovoice.voiceengine.health.EngineCapabilityEvaluator
import com.autovoice.voicecore.health.ChannelComponentReporting
import com.autovoice.voicecore.health.ComponentStatusRegistry
import com.autovoice.voicecore.CloudConfig
import com.autovoice.voicecore.health.*
import com.autovoice.voiceengine.*
import com.autovoice.voiceengine.api.arbiter.DecisionSink
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class GatewayConnectionHealthTest {
    private val cfg = CloudConfig(enabled = true, gatewayUrl = "ws://localhost/", waitMs = 10)
    private fun CoroutineScope.runner(lease: FakeLease, enabled: Boolean = true) =
        GatewayRecognitionRuntime(lease, cfg.copy(enabled = enabled), DecisionSink {}, this,
            recognitionGate = RecognitionGate(), asrModule = AsrModule(), nluModule = NluModule())

    @Test fun rejectedWarmupRetryLossAndRecoveryOwnFreshHealthAttempts() = runBlocking {
        val lease = FakeLease()
        val runner = runner(lease)
        var attempt = 0L
        val recover = CompletableDeferred<Unit>()
        fun report(outcome: CloudConnectionOutcome) =
            lease.observer!!.onDiagnostic(CloudConnectionDiagnostic(attempt, outcome))
        lease.onReady = {
            attempt++
            report(CloudConnectionOutcome.STARTED)
            if (attempt == 4L) recover.await()
            if (attempt % 2 == 1L) {
                report(CloudConnectionOutcome.FAILED)
                error("secret-url-token")
            }
            report(CloudConnectionOutcome.READY)
        }
        val registry = ComponentStatusRegistry()
        val reporting = ChannelComponentReporting(registry,"open",registry.beginGeneration("open"));reporting.registerDefaults()
        val config = reporting.reporter("config");config.report(config.start("fixture"),ComponentUpdate.ready())
        for (id in listOf("frontend","vad")) {
            val r = reporting.reporter(id);r.report(r.start("fixture"),ComponentUpdate.ready())
        }
        val binding = VoiceEngineFactory.bindCloudHealth(runner,reporting.reporter("cloud"),true)
        val diagnostics = java.util.concurrent.CopyOnWriteArrayList<CloudConnectionDiagnostic>()
        val diagnosticBinding = runner.onConnectionDiagnostic
        runner.onConnectionDiagnostic = { diagnostics.add(it);diagnosticBinding(it) }
        val losses = AtomicInteger();runner.onCloudUnavailable = { losses.incrementAndGet() }
        suspend fun awaitStatus(test: (ComponentStatus) -> Boolean): ComponentStatus = withTimeout(5000) {
            while (true) { val s = registry.snapshot.value.components.getValue("cloud");if (test(s)) return@withTimeout s;delay(5) }
            error("unreachable")
        }
        try {
            runner.warmUp()
            val failed = awaitStatus { it.lifecycle == Lifecycle.FAILED }
            assertEquals(0,losses.get());assertTrue(failed.error!!.retryable)
            assertFalse(registry.snapshot.value.toString().contains("secret-url-token"))
            runner.warmUp()
            val ready = awaitStatus { it.lifecycle == Lifecycle.READY && it.health == Health.HEALTHY }
            assertNotEquals(failed.attemptId,ready.attemptId);assertEquals(2,attempt.toInt())
            report(CloudConnectionOutcome.LOST)
            lease.observer!!.onLost()
            val lost = awaitStatus { it.health == Health.UNAVAILABLE }
            assertEquals(Lifecycle.READY,lost.lifecycle);assertEquals(ready.attemptId,lost.attemptId)
            withTimeout(1000) { while (losses.get() == 0) delay(5) }
            runner.warmUp()
            withTimeout(5000) { while (diagnostics.none { it.attempt == 3L && it.outcome == CloudConnectionOutcome.FAILED }) delay(5) }
            val retryFailed = awaitStatus { it.health == Health.UNAVAILABLE && it.sequence > lost.sequence }
            assertEquals(Lifecycle.READY,retryFailed.lifecycle);assertEquals(ready.attemptId,retryFailed.attemptId)
            runner.warmUp()
            withTimeout(5000) { while (attempt != 4L) yield() }
            val reconnecting = registry.snapshot.value.components.getValue("cloud")
            assertEquals(Lifecycle.READY,reconnecting.lifecycle);assertEquals(ready.attemptId,reconnecting.attemptId)
            val pending = EngineCapabilityEvaluator.evaluate(registry.snapshot.value,true)
            assertNotEquals(CapabilityAvailability.AVAILABLE,pending.features["cloud"])
            assertTrue(pending.canSubmitText) // Explicit on-demand retry stays allowed.
            recover.complete(Unit)
            val recovered = awaitStatus { it.lifecycle == Lifecycle.READY && it.health == Health.HEALTHY }
            assertEquals(ready.attemptId,recovered.attemptId);assertEquals(4,attempt.toInt())
            assertEquals(CapabilityAvailability.AVAILABLE,EngineCapabilityEvaluator.evaluate(registry.snapshot.value,true).features["cloud"])
            assertEquals(listOf(1L,2L,3L,4L),diagnostics.filter { it.outcome == CloudConnectionOutcome.STARTED }.map { it.attempt })
            assertEquals(2,registry.snapshot.value.recentEvents.count { it.descriptor.componentId == "cloud" && it.update.lifecycle == Lifecycle.INITIALIZING })
            binding.accept(CloudConnectionDiagnostic(1,CloudConnectionOutcome.FAILED))
            assertEquals(recovered,registry.snapshot.value.components.getValue("cloud"))
            binding.close();runner.close()
            val closed = registry.snapshot.value.components.getValue("cloud")
            binding.accept(CloudConnectionDiagnostic(100,CloudConnectionOutcome.STARTED))
            runner.warmUp();delay(30)
            assertEquals(closed,registry.snapshot.value.components.getValue("cloud"));assertEquals(4,attempt.toInt())
            val generation = registry.beginGeneration("open")
            val newer = ChannelComponentReporting(registry,"open",generation);newer.registerDefaults()
            binding.accept(CloudConnectionDiagnostic(101,CloudConnectionOutcome.FAILED))
            assertEquals(generation,registry.snapshot.value.generation)
        } finally { recover.complete(Unit); runner.close(); binding.close() }
    }

    @Test fun disabledCloudNeverWarmsOrRegisters() = runBlocking {
        val lease = FakeLease()
        var calls = 0
        lease.onReady = { calls++ }
        val disabled = runner(lease, false)
        try {
            disabled.warmUp()
            yield()
            assertEquals(0, calls)
            assertNull(lease.observer)
        } finally { disabled.close() }
    }

    @Test fun queuedCallbacksFromRetiredGenerationCannotReachReconnectedEngine() = runBlocking {
        val first = FakeLease()
        val old = runner(first)
        val stale = requireNotNull(first.observer)
        var calls = 0
        old.onConnectionDiagnostic = { calls++ }
        old.onCloudUnavailable = { calls++ }
        old.onCaptionReset = { calls++ }
        old.close()
        val second = FakeLease()
        val next = runner(second)
        try {
            next.onConnectionDiagnostic = { calls++ }
            val ready = CloudConnectionDiagnostic(2, CloudConnectionOutcome.READY)
            second.observer!!.onDiagnostic(ready)
            stale.onLost()
            stale.onDiagnostic(ready)
            stale.onCaptionReset("old")
            assertEquals(1, calls)
        } finally { next.close() }
    }
}
