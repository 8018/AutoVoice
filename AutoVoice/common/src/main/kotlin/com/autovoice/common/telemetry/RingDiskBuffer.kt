package com.autovoice.common.telemetry

import com.google.gson.Gson
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter

/**
 * Inclusive device sequence carried by one uploaded envelope. A turn envelope stamps both fields
 * with the new `device_seq` (`seqStart == seqEnd == new`); non-turn envelopes (late events, nav,
 * heartbeat) send `(0, 0)` so the server's `seqEnd - seqStart + 1` adds zero seqDelta.
 */
data class TelemetrySequenceRange(val start: Long, val end: Long)

/**
 * Bounded, restart-safe NDJSON ring for unsent Telemetry 2.0 JSON envelopes.
 *
 * Only metadata/JSON events are stored here; audio never enters this buffer (the legacy
 * diagnostic-audio upload has its own in-memory queue and reports drops through `droppedAudio`).
 *
 * With a non-null [directory] the queue is persisted to `telemetry-queue.ndjson` (one envelope
 * per line) and the counters/`device_seq` to `telemetry-state.json`. A null directory keeps the
 * exact same accounting in memory only (used by tests / disabled persistence).
 *
 * Capacity is enforced oldest-first on turns (an envelope produced by `end()`), total serialized
 * bytes, and age. Evicted envelopes increment the persistent `droppedJson` counter.
 */
class RingDiskBuffer(
    private val directory: File? = null,
    private val maxTurns: Int = DEFAULT_MAX_TURNS,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val warn: (String, Throwable?) -> Unit = { _, _ -> },
) {
    data class Pending(
        val id: Long,
        val enqueuedAtMs: Long,
        val turn: Boolean,
        val envelope: TelemetryEnvelopeV2,
    )

    private class Record(
        var id: Long = 0L,
        var enqueuedAtMs: Long = 0L,
        var turn: Boolean = false,
        var envelope: TelemetryEnvelopeV2? = null,
    )

    private class State {
        var deviceSeq: Long = 0L
        var droppedJson: Long = 0L
        var droppedAudio: Long = 0L
        var nextId: Long = 1L
    }

    private val gson = Gson()
    private val dataFile = directory?.let { File(it, QUEUE_FILE_NAME) }
    private val stateFile = directory?.let { File(it, STATE_FILE_NAME) }
    private val pending = ArrayDeque<Record>()
    private var state = State()

    init {
        require(maxTurns >= 0) { "maxTurns must be >= 0" }
        require(maxBytes > 0) { "maxBytes must be > 0" }
        require(maxAgeMs > 0) { "maxAgeMs must be > 0" }
        load()
    }

    @Synchronized
    internal fun clear() {
        pending.clear()
        runCatching { persist() }.onFailure { warn("telemetry queue purge failed", null) }
    }

    @Synchronized
    fun currentSeq(): Long = state.deviceSeq

    /**
     * Reserves the next device sequence for one emitted turn: increments then returns
     * `(new, new)` (inclusive single-turn range, e.g. first turn 1,1).
     */
    @Synchronized
    fun allocateTurnSequence(): TelemetrySequenceRange {
        val next = state.deviceSeq + 1L
        state.deviceSeq = next
        persistState()
        return TelemetrySequenceRange(next, next)
    }

    @Synchronized
    fun enqueue(envelope: TelemetryEnvelopeV2, turn: Boolean): Boolean {
        return try {
            val record = Record(state.nextId++, clock(), turn, envelope)
            pending.addLast(record)
            trimLocked()
            persist()
            true
        } catch (failure: Exception) {
            warn("telemetry disk buffer enqueue failed", failure)
            false
        }
    }

    @Synchronized
    fun peekOldest(): Pending? = pending.firstOrNull()?.let { record ->
        record.envelope?.let { Pending(record.id, record.enqueuedAtMs, record.turn, it) }
    }

    /** Removes a successfully uploaded (or permanently rejected) record. */
    @Synchronized
    fun remove(id: Long): Boolean {
        val index = pending.indexOfFirst { it.id == id }
        if (index < 0) return false
        pending.removeAt(index)
        persist()
        return true
    }

    @Synchronized
    fun pendingCount(): Int = pending.size

    @Synchronized
    fun pendingTurns(): Int = pending.count { it.turn }

    @Synchronized
    fun droppedJson(): Long = state.droppedJson

    @Synchronized
    fun droppedAudio(): Long = state.droppedAudio

    @Synchronized
    fun recordJsonDrop(count: Long = 1L) {
        if (count <= 0) return
        state.droppedJson += count
        persistState()
    }

    @Synchronized
    fun recordAudioDrop(count: Long = 1L) {
        if (count <= 0) return
        state.droppedAudio += count
        persistState()
    }

    /** Fresh client-health snapshot. `seqStart/seqEnd` normally come from the stored envelope. */
    @Synchronized
    fun health(
        seqStart: Long = state.deviceSeq,
        seqEnd: Long = seqStart,
        bufferedRounds: Long = pendingTurns().toLong(),
    ): TelemetryClientHealth = TelemetryClientHealth(
        seqStart = maxOf(0L, seqStart),
        seqEnd = maxOf(seqStart, seqEnd),
        droppedJson = state.droppedJson,
        droppedAudio = state.droppedAudio,
        bufferedRounds = maxOf(0L, bufferedRounds),
    )

    private fun trimLocked() {
        var turnCount = pending.count { it.turn }
        var bytes = pending.sumOf { encodedSize(it) }
        val now = clock()
        while (pending.isNotEmpty()) {
            val oldest = pending.first()
            val expired = now - oldest.enqueuedAtMs > maxAgeMs
            if (turnCount <= maxTurns && bytes <= maxBytes && !expired) break
            pending.removeFirst()
            bytes -= encodedSize(oldest)
            if (oldest.turn) turnCount -= 1
            state.droppedJson += 1L
        }
    }

    private fun encodedSize(record: Record): Long =
        gson.toJson(record).toByteArray(Charsets.UTF_8).size.toLong() + 1L

    private fun load() {
        val dir = directory ?: return
        try {
            if (!dir.exists()) dir.mkdirs()
            val stateText = stateFile?.takeIf { it.isFile }?.readText()
            if (!stateText.isNullOrBlank()) {
                state = runCatching { gson.fromJson(stateText, State::class.java) }.getOrNull() ?: State()
            }
            val data = dataFile
            if (data != null && data.isFile) {
                var maxId = 0L
                data.forEachLine { line ->
                    if (line.isBlank()) return@forEachLine
                    val record = runCatching { gson.fromJson(line, Record::class.java) }.getOrNull()
                    if (record != null && record.envelope != null) {
                        pending.addLast(record)
                        if (record.id > maxId) maxId = record.id
                    }
                }
                if (maxId >= state.nextId) state.nextId = maxId + 1
            }
            state.droppedJson = maxOf(0L, state.droppedJson)
            state.droppedAudio = maxOf(0L, state.droppedAudio)
            state.deviceSeq = maxOf(0L, state.deviceSeq)
            state.nextId = maxOf(1L, state.nextId)
            trimLocked()
            persist()
        } catch (failure: Exception) {
            warn("telemetry disk buffer restore failed", failure)
        }
    }

    private fun persist() {
        val dir = directory ?: return
        try {
            if (!dir.exists()) dir.mkdirs()
            val data = dataFile ?: return
            val body = buildString {
                for (record in pending) {
                    val envelope = record.envelope ?: continue
                    append(gson.toJson(record))
                    append('\n')
                }
            }
            atomicWrite(data, body)
            persistState()
        } catch (failure: Exception) {
            warn("telemetry disk buffer persist failed", failure)
        }
    }

    private fun persistState() {
        val file = stateFile ?: return
        try {
            file.parentFile?.mkdirs()
            atomicWrite(file, gson.toJson(state))
        } catch (failure: Exception) {
            warn("telemetry disk buffer state persist failed", failure)
        }
    }

    private fun atomicWrite(file: File, body: String) {
        val temp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(temp).use { output ->
            OutputStreamWriter(output, Charsets.UTF_8).use { writer -> writer.write(body) }
        }
        if (!temp.renameTo(file)) {
            // Windows rename over an existing file can fail; fall back to a direct replace.
            file.writeText(body, Charsets.UTF_8)
            temp.delete()
        }
    }

    companion object {
        const val DEFAULT_MAX_TURNS = 200
        const val DEFAULT_MAX_BYTES = 5L * 1024L * 1024L
        const val DEFAULT_MAX_AGE_MS = 24L * 60L * 60L * 1000L
        const val QUEUE_FILE_NAME = "telemetry-queue.ndjson"
        const val STATE_FILE_NAME = "telemetry-state.json"
    }
}
