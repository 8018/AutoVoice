package com.autovoice.voiceengine.request

import com.autovoice.common.api.TurnRetired
import com.autovoice.common.api.TurnWaitOwner
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import com.autovoice.voicecore.AsrResult
import com.autovoice.voiceengine.api.AsrEvent
import com.autovoice.voiceengine.api.MONO_INPUT_ZONE
import com.autovoice.voiceengine.api.RecognitionSource
import com.autovoice.voiceengine.arbiter.TranscriptArbiter
import com.autovoice.voicecore.DemoConfig
import com.autovoice.voicecore.LocalRequestAdmission
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import com.autovoice.voiceengine.arbiter.ArbitrationOutput
import com.autovoice.voiceengine.arbiter.LocalAdmission
import com.autovoice.voiceengine.arbiter.SemanticArbitration
import com.autovoice.voicecore.session.CloudRequestFailedException
import com.autovoice.voicecore.session.CloudRunner
import com.autovoice.voicecore.session.CloudUnavailableException
import com.autovoice.voicecore.session.LocalChainRunner
import com.autovoice.voiceengine.RecognitionGate
import com.autovoice.voiceengine.api.EngineCommandResult
import com.autovoice.voiceengine.api.EngineResult
import com.autovoice.voiceengine.CloudTextNluEngine
import com.autovoice.voiceengine.api.TextSubmission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Only real winners are delivered; rejection and silence are handled by the dialogue timer. */
fun interface ResultListener {
    fun onResult(utteranceId: String, winner: EngineResult)
    fun onAudioResult(utteranceId: String, winner: EngineResult, doa: Int) = onResult(utteranceId, winner)
}

/** Coordinates producers. Only DM admission can replace the last confirmed submission. */
class CandidateCoordinator(
    private val cfg: DemoConfig,
    private val arbiter: SemanticArbitration,
    private val local: LocalChainRunner,
    private val cloud: CloudRunner,
    private val resultListener: ResultListener = ResultListener { _, _ -> },
    private val cloudText: CloudTextNluEngine? = null,
    private val onTextFailure: (String, Throwable) -> Unit = { _, _ -> },
    private val localInferenceBudgetMs: Long = DEFAULT_LOCAL_INFERENCE_BUDGET_MS,
    private val localClockMs: () -> Long = { System.nanoTime()/1_000_000 },
    private val onLocalAdmissionPressure: (String) -> Unit = {},
    private val onTurnUnrecognized: ((String) -> Unit)? = null,
    private val recognitionGate: RecognitionGate = RecognitionGate(),
    private val onRecognitionStopped: (RecognitionGate.InputPermit) -> Unit = {},
    private val onTurnConfirmed: (String) -> Unit = {},
    onReplyCaption: (String, String) -> Unit = { _, _ -> },
    private val onReleaseReplyText: (String) -> Unit = {},
    private val onTextInputFinalized: (String) -> Unit = {},
    private val turnClockNanos: () -> Long = System::nanoTime,
    candidateDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    // Keep the token beyond job completion: a delivered stream may still own content.
    // The DM serializes admissions. Never invoke channel or job callbacks under ownership.
    private val ownership = Any()
    private class Submission(val id: String) {
        @Volatile var retired = false
        var wait: TurnWaitOwner? = null
        var alarm: Job? = null
        var cloudDone = false
        var audioOpened = false
        @Volatile var job: Job? = null

        fun release() {
            try {
                alarm?.cancel()
                wait?.retire()
            } finally {
                job?.cancel(TurnRetired("SUPERSEDED"))
            }
        }
    }
    private var confirmed: Submission? = null
    private val audioOwners = LinkedHashMap<String, Submission>()

    fun confirmTurn(recordId: String) {
        val previous = synchronized(ownership) {
            if (!live.get()) return
            val next = textRequests[recordId]?.owner ?: audioOwners[recordId] ?: return
            if (next.retired || confirmed === next) return
            val old = confirmed
            confirmed = next
            if (old != null) {
                old.retired = true
                if (textRequests[old.id]?.owner === old) textRequests.remove(old.id)
                audioOwners.remove(old.id, old)
                captions.discard(old.id)
            }
            old
        }
        previous?.release()
        onTurnConfirmed(recordId)
    }

    private fun eligible(owner: Submission) = live.get() && !owner.retired

    // Arm before finalization callbacks and producer dispatch. Local arbitration remains independent.
    private fun Submission.arm() {
        val token = requireNotNull(wait)
        synchronized(ownership) {
            if (!eligible(this)) return
            alarm = candidateScope.launch(start = CoroutineStart.UNDISPATCHED) {
                do {
                    delay(((token.remainingNanos() + 999_999) / 1_000_000).coerceAtLeast(1))
                } while (token.remainingNanos() > 0)
                expireCloud()
            }
        }
    }

    private fun Submission.expireCloud() {
        val text: Boolean
        val audio: Boolean
        val running: Job?
        synchronized(ownership) {
            if (!eligible(this) || cloudDone) return
            cloudDone = true
            alarm?.cancel()
            text = textRequests[id]?.owner === this
            audio = audioOpened
            running = job
            if (text) {
                textRequests.remove(id)
                captions.discard(id)
            }
        }
        wait?.retire()
        running?.cancel(TurnRetired("TIMED_OUT"))
        if (!eligible(this)) return
        if (text) onTextFailure(id, CloudRequestFailedException("turn timed out"))
        if (audio) arbiter.submitCloudUnavailable(id, "cloud_request_failed")
    }

    private fun Submission.claimCloud(): Boolean {
        synchronized(ownership) {
            if (!eligible(this) || cloudDone) return false
            if (requireNotNull(wait).remainingNanos() > 0) {
                cloudDone = true
                alarm?.cancel()
                return true
            }
        }
        expireCloud()
        return false
    }

    private suspend fun Submission.attach(): Boolean {
        val running = currentCoroutineContext().job
        synchronized(ownership) {
            if (!eligible(this) || cloudDone) return false
            if (requireNotNull(wait).remainingNanos() > 0) {
                job = running
                return true
            }
        }
        expireCloud()
        return false
    }

    private fun Submission.finished() = synchronized(ownership) {
        cloudDone = true
        alarm?.cancel()
        job = null
        if (textRequests[id]?.owner === this) textRequests.remove(id)
    }

    val captions = ReplyCaptionArbiter(onReplyCaption)

    fun releaseReplyText(recordId: String) {
        captions.release(recordId)
        onReleaseReplyText(recordId)
    }

    val recognitionEnabled: Boolean get() = recognitionGate.recognitionEnabled

    fun startRecognition(doa: Int): EngineCommandResult {
        return if (recognitionGate.startRecognition(doa)) EngineCommandResult.Accepted else EngineCommandResult.AlreadyInState
    }

    fun stopRecognition(doa: Int): EngineCommandResult {
        val revoked = recognitionGate.revokePermits(doa)
        if (revoked.isEmpty()) return EngineCommandResult.AlreadyInState
        revoked.forEach(onRecognitionStopped)
        return EngineCommandResult.Accepted
    }

    fun restartRecognitionForWake(doa: Int): EngineCommandResult {
        recognitionGate.restartRecognitionForWake(doa).forEach(onRecognitionStopped)
        return EngineCommandResult.Accepted
    }

    init { require(localInferenceBudgetMs in 1..300_000) }
    private val candidateScope = CoroutineScope(SupervisorJob() + candidateDispatcher)
    private val captureLock = Any()
    @Volatile private var transcripts = TranscriptArbiter()

    fun onTranscript(turnId: String, source: RecognitionSource, result: AsrResult, publish: (AsrEvent) -> Unit): Boolean =
        transcripts.submit(turnId, source, result, publish)
    private class TextRequest(val owner: Submission, val text: String, var committed: Boolean = false)
    private val textRequests = HashMap<String, TextRequest>()
    private val acceptedTextIds = LinkedHashSet<String>()
    private val live = AtomicBoolean(true)
    private class OwnedRequest(val finalized: AtomicBoolean, val active: AtomicBoolean, val facts: LocalRequestAdmission)
    private val localRequests = ConcurrentHashMap<String,OwnedRequest>()
    private val acceptedAudioIds = LinkedHashSet<String>()
    internal class CaptureRequest(val id: String, val originalPermit: (() -> Boolean)?) {
        @Volatile var cloudSubmitted = false
            internal set
    }
    @Volatile private var captureRequest: CaptureRequest? = null
    internal fun streamingCapture(id: String): CaptureRequest? = captureRequest?.takeIf { it.id == id }
    fun localAdmission(requestId: String): LocalRequestAdmission? = localRequests[requestId]?.facts?.takeIf { it.ownerLive() }

    val currentCaptureId: String get() = captureRequest?.id.orEmpty()

    /** 云端可达性（spec §5.1）：`onCloudUnavailable()` 置 false 后不再启动云端链；
     *  `onCloudAvailable()` 恢复（Task 20 engine 在话语开始时按网络状态调用）。
     *  @Volatile：会话协程写（onCloudUnavailable/onCloudAvailable），
     *  runTurn 协程读（cloudRouteActive），跨线程可见（Task 14 M2）。 */
    @Volatile
    private var cloudAvailable = true

    /**
     * 本轮云端 VAD 片段。S2S 在首个音频 chunk 到达时就返回 StreamingAudioReply，若把
     * 每个 VAD 片段分别调用 cloud.run，下一片段会在上一回复仍播放/生成时撞上网关 BUSY，
     * 且模型看不到完整话语。这里只收集片段，在 [submitTurn] 原子取快照并整轮调用一次。
     */
    private val cloudSegments = ArrayList<ByteArray>()

    fun beginCapture(captureId: String, doa: Int = MONO_INPUT_ZONE, originalPermitValid: (() -> Boolean)? = null) {
        require(captureId.isNotBlank())
        synchronized(captureLock) {
            synchronized(ownership) {
                if (!live.get() || captureId in audioOwners || confirmed?.id == captureId) return
                audioOwners[captureId] = Submission(captureId)
                if (audioOwners.size > MAX_LOCAL_REQUESTS) audioOwners.remove(audioOwners.keys.first())
            }
            transcripts.clear()
            transcripts = TranscriptArbiter().apply { begin(captureId, doa, originalPermitValid) }
            if (currentCaptureId.isNotEmpty() && currentCaptureId != captureId) captions.discard(currentCaptureId)
            captions.begin(captureId)
            captureRequest = CaptureRequest(captureId, originalPermitValid)
            cloudSegments.clear()
        }
    }

    fun cancelCapture(captureId: String = currentCaptureId): Boolean = synchronized(captureLock) {
        if (captureId.isBlank() || currentCaptureId != captureId) return@synchronized false
        synchronized(ownership) { audioOwners.remove(captureId) }
        captions.discard(captureId)
        transcripts.finish(captureId)
        captureRequest = null
        cloudSegments.clear()
        true
    }

    fun isCapturing(captureId: String = currentCaptureId): Boolean = synchronized(captureLock) {
        captureId.isNotBlank() && currentCaptureId == captureId
    }

    fun appendCloudSegment(captureId: String, segment: ByteArray): Boolean {
        if (segment.isEmpty() || !cloudRouteActive()) return false
        return synchronized(captureLock) {
            if (currentCaptureId != captureId || captureRequest?.originalPermit?.invoke() == false) return@synchronized false
            cloudSegments.add(segment.copyOf())
            true
        }
    }

    fun submitTurn(captureId: String, localAudio: ByteArray, onAccepted: () -> Unit = {}): Boolean {
        var localPressure = false
        val (cloudAudio, recognition, owner) = synchronized(captureLock) {
            if (!live.get() || captureId.isBlank() || currentCaptureId != captureId || captureId in acceptedAudioIds || localRequests.containsKey(captureId)) return false
            val request = captureRequest ?: return false
            val owner = synchronized(ownership) {
                val pending = audioOwners[captureId] ?: return false
                // Publish before revocation becomes visible to the queued sender.
                val accepted = recognitionGate.withPermitLock {
                    if (request.originalPermit?.invoke() == false) false else {
                        request.cloudSubmitted = cloudSegments.isNotEmpty()
                        true
                    }
                }
                if (!accepted) return false
                pending.also { it.wait = TurnWaitOwner(turnClockNanos) }
            }
            request.originalPermit?.let { permit ->
                if (localRequests.size >= MAX_LOCAL_REQUESTS) {
                    localPressure = true
                } else {
                val finalized = AtomicBoolean(false);val active = AtomicBoolean(true)
                val deadline = Math.addExact(localClockMs(),localInferenceBudgetMs)
                localRequests[captureId] = OwnedRequest(finalized,active,LocalRequestAdmission(deadline,
                    finalized::get,permit,{ live.get() && active.get() }))
                }
            }
            acceptedAudioIds.add(captureId)
            if (acceptedAudioIds.size > MAX_LOCAL_REQUESTS) acceptedAudioIds.remove(acceptedAudioIds.first())
            val audio = takeCloudAudioLocked()
            captureRequest = null
            transcripts.finalizeInput(captureId)
            Triple(audio, transcripts, owner)
        }
        if (cloudAudio != null) owner.arm()
        try {
            onAccepted() // Actual accepted endpoint, before any local worker can start.
            localRequests[captureId]?.finalized?.set(true)
        } catch (error: Throwable) {
            owner.finished()
            retireLocal(captureId)
            throw error
        }
        // Pressure denies only fact-dependent native admission. Cloud and legacy local work
        // still own this accepted request; diagnostics must never orphan their producers.
        if (localPressure) runCatching { onLocalAdmissionPressure(captureId) }
        runTurn(captureId, localAudio, cloudAudio, recognition, owner)
        return true
    }

    /** Reserve capacity while DM decides whether to create the turn. */
    fun reserveText(requestId: String, text: String): TextSubmission = synchronized(ownership) {
        require(requestId.isNotBlank() && text.isNotBlank())
        if (!live.get() || cloudText == null || !cfg.cloud.enabled) return TextSubmission.NO_ROUTE
        if (requestId in acceptedTextIds || requestId in textRequests || confirmed?.id == requestId) return TextSubmission.DUPLICATE_REQUEST
        if (textRequests.size >= MAX_TEXT_IN_FLIGHT) return TextSubmission.BUSY
        textRequests[requestId] = TextRequest(Submission(requestId), text)
        acceptedTextIds.add(requestId)
        if (acceptedTextIds.size > MAX_RETAINED_TEXT_IDS) acceptedTextIds.remove(acceptedTextIds.first())
        TextSubmission.ACCEPTED
    }

    fun cancelText(requestId: String): Boolean = synchronized(ownership) {
        val request = textRequests[requestId] ?: return false
        if (request.committed) return false
        textRequests.remove(requestId)
        true
    }

    fun commitText(requestId: String): Boolean {
        val runner = cloudText ?: return false
        val request = synchronized(ownership) {
            val pending = textRequests[requestId] ?: return false
            if (pending.committed) return false
            pending.committed = true
            pending.owner.wait = TurnWaitOwner(turnClockNanos)
            captions.begin(requestId)
            pending
        }
        request.owner.arm()
        try {
            onTextInputFinalized(requestId)
        } catch (failure: Throwable) {
            synchronized(ownership) {
                if (textRequests.remove(requestId, request)) captions.discard(requestId)
                request.owner.finished()
            }
            throw failure
        }
        val owner = request.owner
        if (synchronized(ownership) { !eligible(owner) || owner.cloudDone }) return false
        candidateScope.launch(requireNotNull(owner.wait)) {
            if (!owner.attach()) return@launch
            try {
                val raw = runner.understand(requestId, request.text)
                val selected = TranscriptArbiter(request.text).select(EngineResult.Cloud(raw), candidateScope)
                val reply = (selected as? EngineResult.Cloud)?.reply
                    ?: throw CloudRequestFailedException("conflicting command")
                if (!owner.claimCloud()) return@launch
                synchronized(ownership) {
                    if (!eligible(owner)) return@launch
                    arbiter.openTurn(requestId) { output ->
                        if (eligible(owner) && output is ArbitrationOutput.Winner) {
                            resultListener.onResult(requestId, output.value)
                        }
                    }
                    arbiter.submitCloud(requestId, reply)
                }
            } catch (cancelled: CancellationException) {
                if (eligible(owner)) captions.discard(requestId)
                throw cancelled
            } catch (failure: Throwable) {
                if (owner.claimCloud()) {
                    captions.discard(requestId)
                    onTextFailure(requestId, failure)
                }
            } finally {
                owner.finished()
            }
        }
        return true
    }

    /** 云端不可达（断网/认证失效等，spec §5.1 可达性检查）：此后只跑本地链。 */
    fun onCloudUnavailable() {
        cloudAvailable = false
    }

    /** 云端可达性恢复（Task 20）：engine 在话语开始且网络可用时调用，重新启用云端链。 */
    fun onCloudAvailable() {
        cloudAvailable = true
    }

    /**
     * Starts candidate producers and returns immediately. The coordinator never waits for the
     * arbiter: candidates post messages to a process-lived FIFO pipeline, whose winner callback is
     * later checked against the dialogue state by the application layer.
     */
    private fun runTurn(
        utteranceId: String,
        segment: ByteArray,
        cloudAudio: ByteArray?,
        recognition: TranscriptArbiter,
        owner: Submission,
    ) {
        if (!eligible(owner)) {
            retireLocal(utteranceId)
            return
        }
        arbiter.openTurn(utteranceId, { if (eligible(owner)) recognition.select(it, candidateScope) else null }) { output ->
            if (!eligible(owner)) return@openTurn
            when (output) {
                is ArbitrationOutput.Winner -> {
                    if (output.value is EngineResult.Local) captions.discard(utteranceId)
                    resultListener.onAudioResult(utteranceId, output.value, recognition.zone)
                }
                ArbitrationOutput.Exhausted -> {
                    captions.discard(utteranceId)
                    recognition.finish(utteranceId)
                    onTurnUnrecognized?.invoke(utteranceId)
                }
                else -> Unit
            }
        }

        if (cloudAudio == null) {
            val reason = if (cloudRouteActive()) "no_cloud_segment" else "cloud_unreachable"
            arbiter.submitCloudUnavailable(utteranceId, reason)
            candidateScope.launch {
                val result = runLocal(segment, utteranceId)
                if (!eligible(owner)) return@launch
                arbiter.submitLocal(
                    utteranceId,
                    result,
                    admission = LocalAdmission.IMMEDIATE,
                    immediateReason = reason,
                )
            }
            return
        }

        val expiredBeforeOpen = synchronized(ownership) {
            owner.audioOpened = true
            owner.cloudDone
        }
        if (expiredBeforeOpen && eligible(owner)) arbiter.submitCloudUnavailable(utteranceId, "cloud_request_failed")

        // Start the cloud producer first. FIFO order is determined by actual submitted messages;
        // a synchronous cloud failure must open the local gate before a fast local result is held.
        candidateScope.launch(requireNotNull(owner.wait), start = CoroutineStart.UNDISPATCHED) {
            if (!owner.attach()) return@launch
            try {
                val reply = cloud.run(cloudAudio, utteranceId)
                if (owner.claimCloud()) arbiter.submitCloud(utteranceId, reply)
            } catch (_: TurnRetired) {
                // A peer or local retirement is silent, never a transport failure.
            } catch (error: CloudUnavailableException) {
                if (!owner.claimCloud()) return@launch
                onCloudUnavailable()
                arbiter.submitCloudUnavailable(utteranceId, "cloud_unreachable")
            } catch (error: CloudRequestFailedException) {
                if (owner.claimCloud()) arbiter.submitCloudUnavailable(utteranceId, "cloud_request_failed")
            } finally {
                owner.finished()
            }
        }
        candidateScope.launch {
            val result = runLocal(segment, utteranceId)
            if (eligible(owner)) arbiter.submitLocal(utteranceId, result)
        }
    }

    private suspend fun runLocal(segment: ByteArray, id: String) = try { local.run(segment,id) }
        finally { retireLocal(id) }
    private fun retireLocal(id: String) { localRequests.remove(id)?.active?.set(false) }

    fun close() {
        val remaining = synchronized(ownership) {
            live.set(false)
            val owners = audioOwners.values + textRequests.values.map { it.owner } + listOfNotNull(confirmed)
            confirmed = null
            audioOwners.clear()
            textRequests.clear()
            owners.distinct()
        }
        remaining.forEach { it.release() }
        synchronized(captureLock) {
            captions.clear()
            transcripts.clear()
            localRequests.keys.forEach(::retireLocal)
            captureRequest = null
            cloudSegments.clear()
        }
        candidateScope.cancel()
        arbiter.close()
    }

    /** 原子取走本轮 VAD 片段并按时间顺序拼接；空片段轮返回 null，走本地链。 */
    private fun takeCloudAudioLocked(): ByteArray? {
        val snapshot = cloudSegments.toList()
        cloudSegments.clear()
        if (snapshot.isEmpty()) return null
        val total = snapshot.sumOf { it.size }
        val joined = ByteArray(total)
        var offset = 0
        snapshot.forEach { part ->
            part.copyInto(joined, offset)
            offset += part.size
        }
        return joined
    }

    /** 云端链启动条件（spec §5.1 可达性）：配置开启且云端可达。 */
    private fun cloudRouteActive(): Boolean = cfg.cloud.enabled && cloudAvailable

    companion object {
        private const val MAX_TEXT_IN_FLIGHT = 2
        private const val MAX_RETAINED_TEXT_IDS = 64
        const val DEFAULT_LOCAL_INFERENCE_BUDGET_MS = 60_000L
        private const val MAX_LOCAL_REQUESTS = 64
    }

}
