package com.autovoice.common

import com.autovoice.common.api.SpeechUpload
import com.autovoice.common.api.TurnRetired
import com.autovoice.common.api.TurnWaitOwner
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.gatewayclient.GatewayException
import com.autovoice.voicecore.Reply
import com.autovoice.voicecore.session.CloudRequestFailedException
import com.autovoice.voicecore.session.CloudUnavailableException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield

private const val SPEECH_CHUNK_BYTES = 16_384
/** Roughly four seconds of 16 kHz PCM. Overflow fails the turn rather than growing unbounded. */
private const val LIVE_UPLOAD_QUEUE_CAPACITY = 128

/** Ordinary business speech owns audio_start/chunk/end and per-turn reply correlation, not the socket. */
class GatewayBusinessSpeechChannel(
    private val client: GatewayClient,
    private val bridge: GatewayBridge,
    private val protocol: GatewayProtocolSender,
    private val scope: CoroutineScope,
    private val ensureReady: suspend () -> Unit,
    private val sessionId: () -> String,
    private val location: () -> SpeechPosition?,
    private val onTransportFailure: (Throwable, Boolean) -> Unit,
    private val clearReplyText: (String) -> Unit,
    private val lease: GatewayConnectionOwner.Lease? = null,
) : SpeechUpload {
    private data class LiveUpload(
        val utteranceId: String,
        val coordinates: SpeechPosition?,
        val proposal: GatewayProtocolSender.TurnSnapshot,
        val wait: TurnWaitRegistry.Wait,
        val chunks: Channel<ByteArray> = Channel(LIVE_UPLOAD_QUEUE_CAPACITY),
        var claimed: Boolean = false,
        val inputAllowed: () -> Boolean,
        val sealedSubmission: AtomicReference<(() -> Boolean)?> = AtomicReference(null),
        val admitted: AtomicBoolean = AtomicBoolean(false),
        val audioStarted: AtomicBoolean = AtomicBoolean(false),
        val cancelSent: AtomicBoolean = AtomicBoolean(false),
        val commitSent: AtomicBoolean = AtomicBoolean(false),
    )

    private val uploads = mutableMapOf<String, LiveUpload>()
    // An early result can beat run(). Keep only the result, never the worker or queued PCM.
    private class ResultSlot(val segment: String, val reply: CompletableDeferred<Reply>)
    private val early = LinkedHashMap<String, ResultSlot>()
    internal val uploadCount get() = synchronized(uploads) { uploads.size }
    @Volatile private var liveUpload: LiveUpload? = null
    // Only audio_start carries a segment ID. PCM and audio_end share the socket's current input.
    private val audioWire = Mutex()

    override fun beginStreamingTurn(utteranceId: String, inputAllowed: () -> Boolean) {
        if (utteranceId.isBlank()) return
        if (!inputAllowed()) return
        if (synchronized(uploads) { utteranceId in uploads }) return
        // Capture position at SpeechStart, before connection setup or coroutine scheduling.
        val position = location()
        val snapshot = protocol.capture(utteranceId)
        val upload: LiveUpload
        val superseded = synchronized(uploads) {
            if (utteranceId in uploads || !inputAllowed()) return
            early.remove(utteranceId)
            upload = LiveUpload(utteranceId, position, snapshot,
                bridge.waits.open(UUID.randomUUID().toString(), utteranceId, capture = true, lease = lease),
                inputAllowed = inputAllowed)
            val unfinished = liveUpload?.takeUnless { it.sealedSubmission.get() != null }
            unfinished?.let { uploads.remove(it.utteranceId) }
            uploads[utteranceId] = upload
            liveUpload = upload
            unfinished
        }
        superseded?.wait?.fail(TurnRetired("unfinished capture replaced"))
        val worker = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                executeLiveUpload(upload)
            } catch (error: Throwable) {
                upload.wait.fail(error)
            }
        }
        upload.wait.deferred.invokeOnCompletion {
            synchronized(uploads) {
                if (uploads.remove(utteranceId, upload) && !upload.claimed) {
                    early[utteranceId] = ResultSlot(upload.wait.segmentId, upload.wait.deferred)
                    if (early.size > 128) early.remove(early.keys.first())
                }
                if (liveUpload === upload) liveUpload = null
            }
            upload.chunks.cancel()
            worker.cancel()
        }
    }

    override fun appendStreamingAudio(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        val upload = liveUpload ?: return
        if (upload.sealedSubmission.get() != null || !upload.inputAllowed()) return
        val result = upload.chunks.trySend(pcm.copyOf())
        if (result.isFailure && !result.isClosed) {
            val overflow = CloudRequestFailedException("streaming audio queue overflow")
            upload.chunks.close(overflow)
            if (upload.wait.fail(overflow) && upload.audioStarted.get()) cancelOnce(upload)
        }
    }

    override fun finishStreamingTurn(utteranceId: String, submitted: () -> Boolean) {
        val upload = synchronized(uploads) {
            val current = uploads[utteranceId] ?: return
            if (!current.sealedSubmission.compareAndSet(null, submitted)) return
            current
        }
        upload.wait.startDeadline()
        upload.chunks.close()
    }

    override fun isInputFinalized(utteranceId: String): Boolean =
        synchronized(uploads) { uploads[utteranceId]?.sealedSubmission?.get()?.invoke() == true }

    override fun cancelStreamingTurn(utteranceId: String) {
        val result: ResultSlot?
        val upload = synchronized(uploads) {
            result = early.remove(utteranceId)
            uploads.remove(utteranceId)?.also { if (liveUpload === it) liveUpload = null }
        }
        result?.let { bridge.cancelStream(it.segment) }
        if (upload == null) return
        if (upload.wait.fail(CancellationException("streaming turn discarded")) && upload.audioStarted.get()) {
            cancelOnce(upload)
        }
    }

    override fun commitStreamingTurn(utteranceId: String) {
        val upload = synchronized(uploads) { uploads[utteranceId] } ?: return
        upload.admitted.set(true)
        sendCommitIfReady(upload)
    }

    /** Admission can precede connection and audio_start; send only after both are established. */
    private fun sendCommitIfReady(upload: LiveUpload) {
        if (!upload.admitted.get() || !upload.audioStarted.get()) return
        if (!upload.commitSent.compareAndSet(false, true)) return
        runCatching { protocol.commitTurn(upload.wait.segmentId, upload.utteranceId, upload.wait.activeEpoch()) }
            .onFailure { upload.wait.fail(it) }
    }

    private fun cancelOnce(upload: LiveUpload) {
        if (upload.cancelSent.compareAndSet(false, true)) cancelSent(upload.wait)
    }

    private fun cancelSent(wait: TurnWaitRegistry.Wait) {
        if (wait.remoteSettled) return
        wait.epoch?.let { runCatching { protocol.cancelTurn(wait.segmentId, epoch = it) } }
    }

    private suspend fun executeLiveUpload(upload: LiveUpload) {
        val wait = upload.wait
        audioWire.withLock {
            yield()
            requireQueuedInput(upload)
            ensureReady()
            requireQueuedInput(upload)
            bridge.bind(wait)
            protocol.audioStart(sessionId(), wait.segmentId, upload.utteranceId,
                position = upload.coordinates, proposal = upload.proposal, epoch = wait.activeEpoch())
            upload.audioStarted.set(true)
            // The sender owns the open capture even after wait completion removes the map entry.
            // Release it before another audio_start can acquire the wire.
            try {
                sendCommitIfReady(upload)
                for (chunk in upload.chunks) {
                    requireQueuedInput(upload)
                    protocol.audioChunk(chunk, wait.activeEpoch())
                }
                requireQueuedInput(upload)
                protocol.audioEnd(sessionId(), wait.activeEpoch())
            } catch (failure: Throwable) {
                cancelOnce(upload)
                throw failure
            }
        }
    }

    private fun acceptsQueuedInput(upload: LiveUpload): Boolean =
        upload.inputAllowed() || upload.sealedSubmission.get()?.invoke() == true

    private fun requireQueuedInput(upload: LiveUpload) {
        if (!acceptsQueuedInput(upload)) {
            throw CloudRequestFailedException("recognition stopped before queued audio was sent")
        }
    }

    suspend fun run(segment: ByteArray, utteranceId: String): Reply {
        val owner = coroutineContext[TurnWaitOwner]
        val earlyReply: ResultSlot?
        val upload = synchronized(uploads) {
            earlyReply = early.remove(utteranceId)
            uploads[utteranceId]?.also { it.claimed = true }
        }
        val streaming = upload != null || earlyReply != null
        var sent = false
        var current = upload?.wait
        try {
            if (earlyReply != null) {
                // A stream head can arrive before the engine attaches its submission owner.
                if (owner != null) {
                    bridge.waits.bySegment(earlyReply.segment)?.attach(owner)
                    if (owner.isRetired) throw TurnRetired("SUPERSEDED")
                }
                return earlyReply.reply.await()
            }
            if (upload != null) {
                owner?.let(upload.wait::attach)
                // A result waiter may close the queue, but cannot authorize revoked input.
                upload.wait.startDeadline(owner)
                upload.chunks.close()
                return upload.wait.deferred.await()
            }
            clearReplyText(utteranceId)
            val wait = bridge.waits.open(UUID.randomUUID().toString(), utteranceId, owner = owner, lease = lease)
            current = wait
            return wait.execute {
                val proposal = protocol.capture(utteranceId)
                audioWire.withLock {
                    ensureReady()
                    bridge.bind(wait)
                    protocol.audioStart(sessionId(), wait.segmentId, utteranceId.takeIf { it.isNotBlank() },
                        position = location(), proposal = proposal, epoch = wait.activeEpoch())
                    try {
                        var offset = 0
                        while (offset < segment.size) {
                            val end = minOf(offset + SPEECH_CHUNK_BYTES, segment.size)
                            protocol.audioChunk(segment.copyOfRange(offset, end), wait.activeEpoch())
                            offset = end
                        }
                        protocol.audioEnd(sessionId(), wait.activeEpoch())
                        sent = true
                    } catch (failure: Throwable) {
                        cancelSent(wait)
                        throw failure
                    }
                }
            }
        } catch (error: GatewayRemoteException) {
            clearReplyText(utteranceId)
            if (error.code == "CONNECTION_FAILED" || error.code == "CONNECTION_CLOSED") {
                onTransportFailure(error, streaming)
                throw CloudUnavailableException("speech connection lost", error)
            }
            throw CloudRequestFailedException("speech request failed (${error.code}): ${error.message}", error)
        } catch (error: GatewayException) {
            clearReplyText(utteranceId)
            onTransportFailure(error, streaming)
            throw CloudUnavailableException("speech connection lost", error)
        } catch (retired: TurnRetired) {
            throw retired
        } catch (cancelled: CancellationException) {
            clearReplyText(utteranceId)
            if (current?.fail(cancelled) == true) {
                if (upload?.audioStarted?.get() == true) cancelOnce(upload)
                else if (sent) cancelSent(current)
            }
            throw cancelled
        }
    }

    fun close() {
        val outstanding = synchronized(uploads) {
            liveUpload = null
            early.clear()
            uploads.values.toList().also { uploads.clear() }
        }
        outstanding.forEach {
            it.wait.fail(TurnRetired("runner closed"))
        }
    }
}
