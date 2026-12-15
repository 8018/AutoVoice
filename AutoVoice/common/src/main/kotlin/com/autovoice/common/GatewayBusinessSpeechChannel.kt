package com.autovoice.common

import com.autovoice.common.api.SpeechUpload
import java.util.logging.Level
import java.util.logging.Logger
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.gatewayclient.GatewayConnectionState
import com.autovoice.gatewayclient.GatewayException
import com.autovoice.voicecore.Reply
import com.autovoice.voicecore.session.CloudRequestFailedException
import com.autovoice.voicecore.session.CloudUnavailableException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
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
    private val location: () -> Pair<Double, Double>?,
    private val navigationContext: () -> GatewayNavigationContext?,
    private val onTransportFailure: (Throwable, Boolean) -> Unit,
    private val clearReplyText: (String) -> Unit,
) : SpeechUpload {
    private data class LiveUpload(
        val utteranceId: String,
        val navigationContext: GatewayNavigationContext?,
        val coordinates: Pair<Double, Double>?,
        val proposal: com.autovoice.protocol.navigation.NavigationWire.Reference?,
        val segmentId: String = UUID.randomUUID().toString(),
        val chunks: Channel<ByteArray> = Channel(LIVE_UPLOAD_QUEUE_CAPACITY),
        val reply: CompletableDeferred<Reply> = CompletableDeferred(),
        val inputAllowed: () -> Boolean,
        val inputFinalized: AtomicBoolean = AtomicBoolean(false),
        val admitted: AtomicBoolean = AtomicBoolean(false),
        val audioStarted: AtomicBoolean = AtomicBoolean(false),
        val commitSent: AtomicBoolean = AtomicBoolean(false),
    )

    private val uploads = mutableMapOf<String, LiveUpload>()
    @Volatile private var liveUpload: LiveUpload? = null
    // Only audio_start carries a segment ID. PCM and audio_end share the socket's current input.
    private val audioWire = Mutex()

    override fun beginStreamingTurn(utteranceId: String, inputAllowed: () -> Boolean) {
        if (utteranceId.isBlank()) return
        if (!inputAllowed()) return
        if (synchronized(uploads) { utteranceId in uploads }) return
        // Capture position at SpeechStart, before connection setup or coroutine scheduling.
        val upload = LiveUpload(utteranceId, navigationContext(), location(), protocol.capture(utteranceId),
            inputAllowed = inputAllowed)
        val superseded = synchronized(uploads) {
            if (utteranceId in uploads || !inputAllowed()) return
            val unfinished = liveUpload?.takeUnless { it.inputFinalized.get() }
            unfinished?.let { uploads.remove(it.utteranceId) }
            uploads[utteranceId] = upload
            liveUpload = upload
            unfinished
        }
        superseded?.let {
            it.chunks.cancel(CancellationException("superseded by new streaming turn"))
            it.reply.cancel()
        }
        val worker = scope.launch(start = CoroutineStart.UNDISPATCHED) { executeLiveUpload(upload) }
        upload.reply.invokeOnCompletion { if (it is CancellationException) worker.cancel(it) }
    }

    override fun appendStreamingAudio(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        val upload = liveUpload ?: return
        if (upload.inputFinalized.get() || !acceptsQueuedInput(upload)) return
        val result = upload.chunks.trySend(pcm.copyOf())
        if (result.isFailure && !result.isClosed) {
            val overflow = CloudRequestFailedException("streaming audio queue overflow")
            upload.chunks.close(overflow)
            upload.reply.completeExceptionally(overflow)
        }
    }

    override fun finishStreamingTurn(utteranceId: String) {
        synchronized(uploads) {
            val upload = uploads[utteranceId] ?: return
            upload.inputFinalized.set(true)
            upload.chunks.close()
        }
    }

    override fun isInputFinalized(utteranceId: String): Boolean =
        synchronized(uploads) { uploads[utteranceId]?.inputFinalized?.get() == true }

    override fun cancelStreamingTurn(utteranceId: String) {
        val upload = synchronized(uploads) {
            uploads.remove(utteranceId)?.also { if (liveUpload === it) liveUpload = null }
        } ?: return
        upload.chunks.cancel(CancellationException("streaming turn discarded"))
        upload.reply.cancel()
    }

    override fun commitStreamingTurn(utteranceId: String) {
        val upload = synchronized(uploads) { uploads[utteranceId] } ?: return
        upload.admitted.set(true)
        sendCommitIfReady(upload)
    }

    /** Admission can precede connection and audio_start; send only after both are established. */
    private fun sendCommitIfReady(upload: LiveUpload) {
        if (!upload.admitted.get() || !upload.audioStarted.get()) return
        if (sessionId().isBlank() || client.connectionState.value != GatewayConnectionState.READY) return
        if (!upload.commitSent.compareAndSet(false, true)) return
        runCatching { protocol.commitTurn(upload.segmentId, upload.utteranceId) }
            .onFailure {
                upload.commitSent.set(false)
                Logger.getLogger("GatewayBusinessSpeech").log(Level.WARNING, "turn commit send failed", it)
            }
    }

    private suspend fun executeLiveUpload(upload: LiveUpload) {
        val slot = bridge.newReplySlot(upload.segmentId, upload.utteranceId)
        try {
            audioWire.withLock {
                // Reserve the wire in capture order, then perform connection and writes on the worker.
                yield()
                requireQueuedInput(upload)
                ensureReady()
                requireQueuedInput(upload)
                val coordinates = upload.coordinates
                protocol.audioStart(
                    sessionId(), upload.segmentId, upload.utteranceId,
                    coordinates?.first, coordinates?.second,
                    navigationContext = upload.navigationContext,
                    proposal = upload.proposal,
                )
                upload.audioStarted.set(true)
                sendCommitIfReady(upload)
                for (chunk in upload.chunks) {
                    requireQueuedInput(upload)
                    protocol.audioChunk(chunk)
                }
                requireQueuedInput(upload)
                protocol.audioEnd(sessionId())
            }
            upload.reply.complete(slot.await())
        } catch (cancelled: CancellationException) {
            if (upload.audioStarted.get() && sessionId().isNotBlank() && client.connectionState.value == GatewayConnectionState.READY) {
                runCatching { protocol.cancelTurn(upload.segmentId) }
            }
            bridge.cancelStream(upload.segmentId)
            upload.reply.cancel(cancelled)
        } catch (error: GatewayRemoteException) {
            val lost = error.code == "CONNECTION_FAILED" || error.code == "CONNECTION_CLOSED"
            if (lost) onTransportFailure(error, true)
            upload.reply.completeExceptionally(
                if (lost) CloudUnavailableException("流式云端链路故障：${error.message}", error)
                else CloudRequestFailedException("流式云端请求失败（${error.code}）：${error.message}", error),
            )
        } catch (error: GatewayException) {
            onTransportFailure(error, true)
            upload.reply.completeExceptionally(CloudUnavailableException("流式云端链路故障：${error.message}", error))
        } catch (error: CloudRequestFailedException) {
            if (upload.audioStarted.get() && client.connectionState.value == GatewayConnectionState.READY) {
                runCatching { protocol.cancelTurn(upload.segmentId) }
            }
            bridge.cancelStream(upload.segmentId)
            upload.reply.completeExceptionally(error)
        } finally {
            bridge.clearReplySlot(slot)
        }
    }

    private fun acceptsQueuedInput(upload: LiveUpload): Boolean =
        upload.inputFinalized.get() || upload.inputAllowed()

    private fun requireQueuedInput(upload: LiveUpload) {
        if (!acceptsQueuedInput(upload)) {
            throw CloudRequestFailedException("recognition stopped before queued audio was sent")
        }
    }

    suspend fun run(segment: ByteArray, utteranceId: String): Reply {
        synchronized(uploads) { uploads[utteranceId] }?.let { upload ->
            upload.chunks.close()
            return try { upload.reply.await() } finally {
                synchronized(uploads) {
                    uploads.remove(utteranceId, upload)
                    if (liveUpload === upload) liveUpload = null
                }
            }
        }
        clearReplyText(utteranceId)
        val segmentId = UUID.randomUUID().toString()
        val context = navigationContext()
        val proposal = protocol.capture(utteranceId)
        val slot = bridge.newReplySlot(segmentId, utteranceId)
        try {
            // Once audio_start is attempted, a transport failure ends this turn. PCM is never replayed.
            audioWire.withLock {
                ensureReady()
                val coordinates = location()
                protocol.audioStart(
                    sessionId(), segmentId, utteranceId.takeIf { it.isNotBlank() },
                    coordinates?.first, coordinates?.second, 0, navigationContext = context,
                    proposal = proposal,
                )
                var offset = 0
                while (offset < segment.size) {
                    val end = minOf(offset + SPEECH_CHUNK_BYTES, segment.size)
                    protocol.audioChunk(segment.copyOfRange(offset, end))
                    offset = end
                }
                protocol.audioEnd(sessionId())
            }
            return slot.await()
        } catch (error: GatewayRemoteException) {
            clearReplyText(utteranceId)
            if (error.code == "CONNECTION_FAILED" || error.code == "CONNECTION_CLOSED") {
                onTransportFailure(error, false)
                throw CloudUnavailableException("云端链路故障，本轮已结束：${error.message}", error)
            }
            throw CloudRequestFailedException("云端请求失败（${error.code}）：${error.message}", error)
        } catch (error: GatewayException) {
            clearReplyText(utteranceId)
            onTransportFailure(error, false)
            throw CloudUnavailableException("云端链路故障，本轮已结束：${error.message}", error)
        } catch (cancelled: CancellationException) {
            clearReplyText(utteranceId)
            runCatching { protocol.cancelTurn(segmentId) }
            bridge.cancelStream(segmentId)
            throw cancelled
        } finally {
            bridge.clearReplySlot(slot)
        }
    }

    fun close() {
        val outstanding = synchronized(uploads) {
            liveUpload = null
            uploads.values.toList().also { uploads.clear() }
        }
        outstanding.forEach {
            it.chunks.close(CancellationException("gateway runner closed"))
            it.reply.cancel()
        }
    }
}
