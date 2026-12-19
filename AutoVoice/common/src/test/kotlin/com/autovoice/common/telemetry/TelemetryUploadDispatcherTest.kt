package com.autovoice.common.telemetry

import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TelemetryUploadDispatcherTest {
    @Test
    fun `JSON queue is bounded, ordered, and drains after close`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val received = Collections.synchronizedList(mutableListOf<String>())
        val transport = object : TelemetryTransport {
            override suspend fun postRound(round: TelemetryRoundPayload): Int {
                firstStarted.complete(Unit)
                releaseFirst.await()
                received.add("round:${round.utteranceId}")
                return 200
            }

            override suspend fun postEvents(batch: TelemetryEventBatch): Int {
                received.add("events:${batch.utteranceId}")
                return 200
            }

            override suspend fun postAudio(utteranceId: String, deviceId: String?, pcm: ByteArray) = 200
        }
        try {
            val dispatcher = TelemetryUploadDispatcher(scope, transport, jsonCapacity = 1)
            assertTrue(dispatcher.postRound(round("first")))
            withTimeout(2_000) { firstStarted.await() }
            assertTrue(dispatcher.postEvents(batch("second")))
            assertFalse(dispatcher.postRound(round("overflow")))
            dispatcher.close()
            assertFalse(dispatcher.postEvents(batch("after-close")))
            releaseFirst.complete(Unit)
            withTimeout(2_000) {
                while (received.size < 2) delay(10)
            }
            assertEquals(listOf("round:first", "events:second"), received.toList())
        } finally {
            releaseFirst.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun `blocked audio upload does not delay JSON`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val audioStarted = CompletableDeferred<Unit>()
        val releaseAudio = CompletableDeferred<Unit>()
        val jsonSent = CompletableDeferred<Unit>()
        val transport = object : TelemetryTransport {
            override suspend fun postRound(round: TelemetryRoundPayload): Int {
                jsonSent.complete(Unit)
                return 200
            }

            override suspend fun postEvents(batch: TelemetryEventBatch) = 200

            override suspend fun postAudio(utteranceId: String, deviceId: String?, pcm: ByteArray): Int {
                audioStarted.complete(Unit)
                releaseAudio.await()
                return 200
            }
        }
        try {
            val dispatcher = TelemetryUploadDispatcher(scope, transport)
            assertTrue(dispatcher.postAudio("utt", "device", byteArrayOf(1)))
            withTimeout(2_000) { audioStarted.await() }
            assertTrue(dispatcher.postRound(round("json")))
            withTimeout(2_000) { jsonSent.await() }
            dispatcher.close()
        } finally {
            releaseAudio.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun `close cancels an unresponsive upload after grace period`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val transport = object : TelemetryTransport {
            override suspend fun postRound(round: TelemetryRoundPayload): Int {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }

            override suspend fun postEvents(batch: TelemetryEventBatch) = 200
            override suspend fun postAudio(utteranceId: String, deviceId: String?, pcm: ByteArray) = 200
        }
        try {
            val dispatcher = TelemetryUploadDispatcher(scope, transport, closeGraceMs = 25)
            assertTrue(dispatcher.postRound(round("waiting")))
            withTimeout(2_000) { started.await() }
            dispatcher.close()
            withTimeout(2_000) { cancelled.await() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `v2 envelopes persist on failure and drain oldest first with health and seq continuity`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dir = java.nio.file.Files.createTempDirectory("telemetry-dispatch").toFile()
        val buffer = RingDiskBuffer(dir, clock = { 1_000L })
        val healthByEvent = Collections.synchronizedMap(mutableMapOf<String, TelemetryClientHealth>())
        var failing = true
        val transport = object : TelemetryTransport {
            override suspend fun postRound(round: TelemetryRoundPayload) = 200
            override suspend fun postEvents(batch: TelemetryEventBatch) = 200
            override suspend fun postAudio(utteranceId: String, deviceId: String?, pcm: ByteArray) = 200
            override suspend fun postEnvelope(envelope: TelemetryEnvelopeV2, gzip: Boolean): Int {
                if (gzip.not()) return 400
                if (failing) return 503
                for (event in envelope.events) healthByEvent[event.eventUid] = envelope.clientHealth
                return 202
            }
        }
        try {
            val dispatcher = TelemetryUploadDispatcher(
                scope, transport, buffer = buffer,
                retryDelaysMs = listOf(25L, 50L, 100L), closeGraceMs = 2_000L,
            )
            assertTrue(dispatcher.postEnvelope(envelope("turn-1"), turn = true))
            assertTrue(dispatcher.postEnvelope(envelope("turn-2"), turn = true))
            withTimeout(3_000) { while (buffer.pendingTurns() < 2) delay(10) }
            assertEquals(2, buffer.pendingTurns(), "503 后离线轮次落盘")
            assertEquals("turn-1", buffer.peekOldest()?.envelope?.events?.first()?.turnId)
            assertEquals("turn-1", RingDiskBuffer(dir, clock = { 1_000L }).peekOldest()?.envelope?.events?.first()?.turnId, "重启可恢复")

            failing = false
            withTimeout(5_000) { while (buffer.pendingCount() > 0) delay(10) }
            assertEquals(listOf("turn-1:client:0", "turn-2:client:0"), healthByEvent.keys.toList(), "成功补传按最旧优先")
            val first = requireNotNull(healthByEvent["turn-1:client:0"])
            val second = requireNotNull(healthByEvent["turn-2:client:0"])
            assertEquals(1L, first.seqStart, "turn envelope carries inclusive new device_seq")
            assertEquals(1L, first.seqEnd)
            assertEquals(2L, second.seqStart, "设备 seq 连续分配")
            assertEquals(2L, second.seqEnd)
            assertTrue(first.bufferedRounds >= 2 && second.bufferedRounds >= 1)
            assertEquals(0, RingDiskBuffer(dir).pendingCount(), "成功后从磁盘移除")
            dispatcher.close()
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `oversized audio only increments persistent droppedAudio and never enters JSON buffer`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val buffer = RingDiskBuffer(null)
        val transport = object : TelemetryTransport {
            override suspend fun postRound(round: TelemetryRoundPayload) = 200
            override suspend fun postEvents(batch: TelemetryEventBatch) = 200
            override suspend fun postAudio(utteranceId: String, deviceId: String?, pcm: ByteArray) = 200
            override suspend fun postEnvelope(envelope: TelemetryEnvelopeV2, gzip: Boolean) = 202
        }
        try {
            val dispatcher = TelemetryUploadDispatcher(scope, transport, buffer = buffer)
            assertFalse(dispatcher.postAudio("turn", "device", ByteArray(1_920_001)))
            assertEquals(1L, buffer.droppedAudio())
            assertEquals(0, buffer.pendingCount())
            assertEquals(0, buffer.pendingTurns())
            dispatcher.close()
        } finally {
            scope.cancel()
        }
    }

    private fun round(id: String) = TelemetryRoundPayload(id, "session", "device", "button", 1, 2, emptyList())

    private fun batch(id: String) = TelemetryEventBatch(id, emptyList())

    private fun envelope(turnId: String) = TelemetryEnvelopeV2(
        deviceId = "device",
        events = listOf(
            TelemetryEventV2(
                eventUid = "$turnId:client:0", turnId = turnId, sessionId = "session",
                stage = "execute", eventEpochMs = 1L, payload = mapOf("result" to "applied"),
            ),
        ),
    )
}
