package com.autovoice.common.telemetry

import com.google.gson.Gson
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class RingDiskBufferTest {
    @TempDir
    lateinit var tempDir: Path

    private fun envelope(turnId: String, text: String = "hello") = TelemetryEnvelopeV2(
        deviceId = "device-1",
        deviceModel = "Xiaomi 14",
        appFlavor = "open",
        appVersion = "1.5.0",
        configVersion = "cfg-1",
        networkType = "wifi",
        events = listOf(
            TelemetryEventV2(
                eventUid = "$turnId:client:0",
                turnId = turnId,
                sessionId = "session-1",
                emitter = "client",
                stage = "execute",
                phase = "point",
                eventEpochMs = 1_000L,
                deviceMonoMs = 10L,
                durationMs = 5L,
                level = "info",
                result = "applied",
                domain = "vehicle",
                operationId = "climate.set",
                payload = mapOf("text" to text, "domain" to "vehicle", "result" to "applied"),
            ),
        ),
    )

    @Test
    fun `offline envelopes persist and are restored after restart with seq continuity`() {
        val dir = tempDir.toFile()
        val first = RingDiskBuffer(dir, maxTurns = 10, maxBytes = 5_000_000L, maxAgeMs = 86_400_000L, clock = { 1_000L })
        assertEquals(TelemetrySequenceRange(1, 1), first.allocateTurnSequence())
        assertTrue(first.enqueue(envelope("turn-1"), turn = true))
        first.recordJsonDrop(2)
        first.recordAudioDrop(3)
        assertEquals(TelemetrySequenceRange(2, 2), first.allocateTurnSequence())
        assertTrue(first.enqueue(envelope("turn-2"), turn = true))

        val restarted = RingDiskBuffer(dir, maxTurns = 10, maxBytes = 5_000_000L, maxAgeMs = 86_400_000L, clock = { 2_000L })
        assertEquals(2, restarted.pendingCount(), "restart 后待上传轮次恢复")
        assertEquals(2, restarted.pendingTurns())
        assertEquals(2L, restarted.currentSeq(), "device_seq 持久化")
        assertEquals(2L, restarted.droppedJson())
        assertEquals(3L, restarted.droppedAudio())
        assertEquals("turn-1", restarted.peekOldest()?.envelope?.events?.first()?.turnId, "最旧的先上传")
        assertEquals(TelemetrySequenceRange(3, 3), restarted.allocateTurnSequence(), "重启后 seq 连续递增")

        assertTrue(restarted.remove(restarted.peekOldest()!!.id))
        assertEquals(1, restarted.pendingCount())
        val third = RingDiskBuffer(dir, clock = { 3_000L })
        assertEquals(1, third.pendingCount())
        assertEquals("turn-2", third.peekOldest()?.envelope?.events?.first()?.turnId)
        assertEquals(3L, third.currentSeq())
    }

    @Test
    fun `cap eviction trims oldest turns and records droppedJson persistently`() {
        val dir = tempDir.toFile()
        val buffer = RingDiskBuffer(dir, maxTurns = 2, clock = { 1_000L })
        repeat(3) { index ->
            buffer.allocateTurnSequence()
            assertTrue(buffer.enqueue(envelope("turn-${index + 1}"), turn = true))
        }
        assertEquals(2, buffer.pendingCount())
        assertEquals(2, buffer.pendingTurns())
        assertEquals("turn-2", buffer.peekOldest()?.envelope?.events?.first()?.turnId)
        assertEquals(1L, buffer.droppedJson())

        val restarted = RingDiskBuffer(dir, maxTurns = 2, clock = { 1_000L })
        assertEquals(2, restarted.pendingCount())
        assertEquals("turn-2", restarted.peekOldest()?.envelope?.events?.first()?.turnId)
        assertEquals(1L, restarted.droppedJson(), "淘汰计数在重启后保留")
        assertEquals(3L, restarted.currentSeq(), "被淘汰轮次仍占用 device_seq")
    }

    @Test
    fun `byte cap and age cap evict oldest first`() {
        val dir = tempDir.toFile()
        var now = 1_000L
        val byBytes = RingDiskBuffer(dir, maxTurns = 100, maxBytes = 6_000L, maxAgeMs = 86_400_000L, clock = { now })
        byBytes.allocateTurnSequence()
        assertTrue(byBytes.enqueue(envelope("big-1", "x".repeat(4_000)), turn = true))
        byBytes.allocateTurnSequence()
        assertTrue(byBytes.enqueue(envelope("big-2", "y".repeat(4_000)), turn = true))
        assertEquals(1, byBytes.pendingCount(), "5MB 类字节上限淘汰最旧")
        assertEquals("big-2", byBytes.peekOldest()?.envelope?.events?.first()?.turnId)
        assertEquals(1L, byBytes.droppedJson())

        val ageDir = Files.createDirectory(tempDir.resolve("age")).toFile()
        val byAge = RingDiskBuffer(ageDir, maxTurns = 100, maxBytes = 5_000_000L, maxAgeMs = 1_000L, clock = { now })
        byAge.allocateTurnSequence()
        byAge.enqueue(envelope("old"), turn = true)
        now = 3_000L
        byAge.allocateTurnSequence()
        byAge.enqueue(envelope("fresh"), turn = true)
        assertEquals(1, byAge.pendingCount(), "24h 类时限淘汰过期记录")
        assertEquals("fresh", byAge.peekOldest()?.envelope?.events?.first()?.turnId)
        assertEquals(1L, byAge.droppedJson())
    }

    @Test
    fun `NDJSON stores only JSON envelopes and ignores a corrupt trailing line`() {
        val dir = tempDir.toFile()
        val warnings = mutableListOf<String>()
        val buffer = RingDiskBuffer(dir, clock = { 1_000L }, warn = { message, error -> warnings.add("$message :: $error") })
        buffer.allocateTurnSequence()
        buffer.enqueue(envelope("turn-1", "你好，导航到深圳北站"), turn = true)
        val queue = java.io.File(dir, RingDiskBuffer.QUEUE_FILE_NAME)
        assertTrue(queue.isFile, "queue file missing; warnings=$warnings; files=${dir.list()?.toList()}")
        val lines = queue.readLines().filter { it.isNotBlank() }
        assertEquals(1, lines.size, "一行一个 JSON envelope 的 NDJSON")
        val wrapped = com.google.gson.JsonParser.parseString(lines.first()).asJsonObject
        val parsed = Gson().fromJson(wrapped.get("envelope"), TelemetryEnvelopeV2::class.java)
        assertEquals(2, parsed.schemaVersion)
        assertEquals("turn-1", parsed.events.first().turnId)
        assertEquals("你好，导航到深圳北站", parsed.events.first().payload["text"])
        val lower = queue.readText().lowercase()
        for (forbidden in listOf("pcm", "audio/pcm", "riff", "base64", "gzip")) {
            assertFalse(lower.contains(forbidden), "队列不得包含音频内容: $forbidden")
        }
        assertTrue(java.io.File(dir, RingDiskBuffer.STATE_FILE_NAME).isFile)

        queue.appendText("\n{this is a corrupt trailing line\n")
        val restored = RingDiskBuffer(dir, clock = { 1_000L })
        assertEquals(1, restored.pendingCount(), "损坏的尾行不影响已持久化轮次")
        assertNotNull(restored.peekOldest())
    }
}
