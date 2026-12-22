package com.autovoice.common.telemetry

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Best-effort, bounded uploads. JSON order is preserved independently of diagnostic audio.
 *
 * Telemetry 2.0 envelopes go through a separate worker and a restart-safe [RingDiskBuffer]:
 * they are persisted before the first attempt, retried with 1s → 5s → 30s backoff (then 30s),
 * and drained oldest-first on success. Legacy v1 round/events uploads keep their original
 * single-worker, in-memory behavior so an unavailable v2 endpoint can never stall v1.
 */
internal class TelemetryUploadDispatcher(
    private val scope: CoroutineScope,
    private val transport: TelemetryTransport,
    jsonCapacity: Int = 64,
    audioCapacity: Int = 2,
    private val warn: (String, Throwable?) -> Unit = { _, _ -> },
    private val closeGraceMs: Long = 5_000L,
    buffer: RingDiskBuffer? = null,
    private val retryDelaysMs: List<Long> = listOf(1_000L, 5_000L, 30_000L),
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private sealed interface JsonUpload {
        data class Round(val body: TelemetryRoundPayload) : JsonUpload
        data class Events(val body: TelemetryEventBatch) : JsonUpload
    }

    private data class EnvelopeUpload(val envelope: TelemetryEnvelopeV2, val turn: Boolean)
    private data class AudioUpload(val utteranceId: String, val deviceId: String?, val pcm: ByteArray)

    private enum class Delivery { SUCCESS, RETRY, DROP }

    private val jsonQueue = Channel<JsonUpload>(jsonCapacity)
    private val envelopeQueue = Channel<EnvelopeUpload>(maxOf(jsonCapacity, 64))
    private val audioQueue = Channel<AudioUpload>(audioCapacity)
    private val droppedJson = AtomicInteger()
    private val droppedAudio = AtomicInteger()
    private val closed = AtomicBoolean()
    private val pendingStore: RingDiskBuffer = buffer ?: RingDiskBuffer(directory = null, warn = warn)

    private val jsonWorker = scope.launch(Dispatchers.IO) {
        for (upload in jsonQueue) {
            send(if (upload is JsonUpload.Round) "round" else "events") {
                when (upload) {
                    is JsonUpload.Round -> transport.postRound(upload.body)
                    is JsonUpload.Events -> transport.postEvents(upload.body)
                }
            }
        }
    }
    private val envelopeWorker = scope.launch(Dispatchers.IO) { envelopeLoop() }
    private val audioWorker = scope.launch(Dispatchers.IO) {
        for (upload in audioQueue) {
            send("audio") { transport.postAudio(upload.utteranceId, upload.deviceId, upload.pcm) }
        }
    }

    fun postRound(round: TelemetryRoundPayload): Boolean = enqueueJson(JsonUpload.Round(round))

    fun postEvents(batch: TelemetryEventBatch): Boolean = enqueueJson(JsonUpload.Events(batch))

    /** Returns true when all envelope chunks were accepted (queued or persisted). */
    fun postEnvelope(envelope: TelemetryEnvelopeV2, turn: Boolean): Boolean {
        if (closed.get()) {
            noteEnvelopeDrop()
            return false
        }
        val chunks = if (envelope.events.size > MAX_EVENTS_PER_ENVELOPE) {
            envelope.events.chunked(MAX_EVENTS_PER_ENVELOPE).map { envelope.copy(events = it) }
        } else {
            listOf(envelope)
        }
        var accepted = true
        chunks.forEachIndexed { index, chunk ->
            if (envelopeQueue.trySend(EnvelopeUpload(chunk, turn && index == 0)).isFailure) {
                accepted = false
                noteEnvelopeDrop()
            }
        }
        return accepted
    }

    fun postAudio(utteranceId: String, deviceId: String?, pcm: ByteArray): Boolean {
        if (pcm.size > MAX_AUDIO_UPLOAD_BYTES) {
            noteAudioDrop()
            return false
        }
        val accepted = audioQueue.trySend(AudioUpload(utteranceId, deviceId, pcm)).isSuccess
        if (!accepted) noteAudioDrop()
        return accepted
    }

    /** Drain briefly, then cancel pending calls so an engine close cannot retain a long upload backlog. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        jsonQueue.close()
        envelopeQueue.close()
        audioQueue.close()
        scope.launch(Dispatchers.IO) {
            delay(closeGraceMs)
            jsonWorker.cancel()
            envelopeWorker.cancel()
            audioWorker.cancel()
        }
    }

    private var revoked = false

    fun revoke() {
        closed.set(true)
        jsonWorker.cancel()
        envelopeWorker.cancel()
        audioWorker.cancel()
        jsonQueue.cancel()
        envelopeQueue.cancel()
        audioQueue.cancel()
        synchronized(pendingStore) {
            revoked = true
            pendingStore.clear()
        }
    }

    private fun enqueueJson(upload: JsonUpload): Boolean {
        val accepted = jsonQueue.trySend(upload).isSuccess
        if (!accepted) noteDrop("JSON", droppedJson)
        return accepted
    }

    private suspend fun send(kind: String, request: suspend () -> Int) {
        try {
            val code = request()
            if (code !in 200..299) warn("telemetry $kind upload failed: http $code", null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            warn("telemetry $kind upload failed", null)
        }
    }

    private suspend fun envelopeLoop() {
        var failures = 0
        var retryAt = 0L
        var queueClosed = false

        suspend fun absorb(uploads: List<EnvelopeUpload>) {
            for (upload in uploads) {
                if (upload.envelope.events.isEmpty()) {
                    // Health-only heartbeat. It is never persisted: when offline there is nothing
                    // useful to replay and later envelopes carry the accumulated counters anyway.
                    if (pendingStore.peekOldest() == null && nowMs() >= retryAt) {
                        try {
                            transport.postEnvelope(
                                upload.envelope.copy(
                                    schemaVersion = TelemetrySchemaV2.SCHEMA_VERSION,
                                    clientHealth = pendingStore.health(0L, 0L),
                                ),
                                gzip = true,
                            )
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            warn("telemetry v2 heartbeat failed", null)
                        }
                    }
                    continue
                }
                // Turn envelopes carry the inclusive new device_seq; non-turn envelopes (late
                // events, navigation, heartbeats) send 0,0 so they add no seqDelta server-side.
                val sequence = if (upload.turn) {
                    pendingStore.allocateTurnSequence()
                } else {
                    TelemetrySequenceRange(0L, 0L)
                }
                val stamped = upload.envelope.copy(
                    schemaVersion = TelemetrySchemaV2.SCHEMA_VERSION,
                    clientHealth = pendingStore.health(sequence.start, sequence.end),
                )
                synchronized(pendingStore) {
                    if (!revoked) pendingStore.enqueue(stamped, upload.turn)
                }
            }
        }

        while (currentCoroutineContext().isActive) {
            // Absorb everything immediately available so a long backoff never loses new turns
            // beyond the bounded in-memory channel.
            val ready = mutableListOf<EnvelopeUpload>()
            while (true) {
                val result = envelopeQueue.tryReceive()
                val item = result.getOrNull()
                if (item == null) {
                    if (result.isClosed) queueClosed = true
                    break
                }
                ready.add(item)
            }
            if (ready.isNotEmpty()) absorb(ready)

            val pending = pendingStore.peekOldest()
            if (pending != null) {
                val now = nowMs()
                if (now >= retryAt) {
                    when (deliver(pending)) {
                        Delivery.SUCCESS -> {
                            pendingStore.remove(pending.id)
                            failures = 0
                            retryAt = 0L
                        }
                        Delivery.RETRY -> {
                            val index = failures.coerceIn(0, retryDelaysMs.lastIndex.coerceAtLeast(0))
                            retryAt = nowMs() + (retryDelaysMs.getOrNull(index) ?: 30_000L)
                            if (failures < retryDelaysMs.size) failures += 1
                        }
                        Delivery.DROP -> {
                            pendingStore.remove(pending.id)
                            pendingStore.recordJsonDrop(1)
                        }
                    }
                } else {
                    val waitMs = (retryAt - nowMs()).coerceAtLeast(1L)
                    if (queueClosed) {
                        delay(waitMs)
                    } else {
                        val received = withTimeoutOrNull(waitMs) { envelopeQueue.receiveCatching() }
                        if (received != null) {
                            val item = received.getOrNull()
                            if (item == null) queueClosed = true else absorb(listOf(item))
                        }
                    }
                }
                continue
            }
            if (queueClosed) break
            val received = envelopeQueue.receiveCatching()
            val item = received.getOrNull()
            if (item == null) {
                queueClosed = true
                break
            }
            absorb(listOf(item))
        }
    }

    private suspend fun deliver(pending: RingDiskBuffer.Pending): Delivery {
        val envelope = pending.envelope
        val live = envelope.copy(
            clientHealth = pendingStore.health(
                seqStart = envelope.clientHealth.seqStart,
                seqEnd = envelope.clientHealth.seqEnd,
            ),
        )
        return try {
            val code = transport.postEnvelope(live, gzip = true)
            when {
                code in 200..299 -> Delivery.SUCCESS
                code == 408 || code == 429 || code >= 500 -> {
                    warn("telemetry v2 upload failed: http $code", null)
                    Delivery.RETRY
                }
                else -> {
                    warn("telemetry v2 upload rejected: http $code", null)
                    Delivery.DROP
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: UploadRejected) {
            warn("telemetry v2 authorization rejected", null)
            Delivery.DROP
        } catch (failure: Exception) {
            warn("telemetry v2 upload failed", null)
            Delivery.RETRY
        }
    }

    private fun noteEnvelopeDrop() {
        pendingStore.recordJsonDrop(1)
        val count = droppedJson.incrementAndGet()
        if (count == 1 || count % 64 == 0) warn("telemetry v2 envelope queue full or closed; dropped=$count", null)
    }

    private fun noteAudioDrop() {
        noteDrop("audio", droppedAudio)
        pendingStore.recordAudioDrop(1)
    }

    private fun noteDrop(kind: String, counter: AtomicInteger) {
        val count = counter.incrementAndGet()
        if (count == 1 || count % 64 == 0) warn("telemetry $kind queue full or closed; dropped=$count", null)
    }

    private companion object {
        const val MAX_AUDIO_UPLOAD_BYTES = 1_920_000
        const val MAX_EVENTS_PER_ENVELOPE = 512
    }
}
