package com.autovoice.audiofrontend.capture

import com.autovoice.audiofrontend.vad.VadEvent
import kotlinx.coroutines.flow.SharedFlow

/** Recorder-owned input epoch; null means idle DSP. Positions remain original capture samples. */
data class CaptureFrontendBatch(val inputEpoch: Long?, val batch: com.autovoice.audiofrontend.FrontendBatch,
    val followUpEpoch: Long? = null, val bargeInEpoch: Long? = null, val speechConfirmedForInput: Boolean = false)
data class CaptureFrontendFailure(val inputEpoch: Long?, val error: com.autovoice.voicecore.health.ComponentError)
data class CaptureCompletion(val inputEpoch: Long?, val batches: List<CaptureFrontendBatch>,
    val tail: ByteArray, val segments: List<ByteArray>, val failure: CaptureFrontendFailure? = null)
data class CaptureStreamingInput(val inputEpoch: Long, val captureStreamEpoch: Long, val startSample: Long)

/** Android 采集驱动边界；实现只管理 AudioRecord/VAD/RNNoise 资源，不决定音频去向。 */
interface RecordingCapture : AutoCloseable {
    val frontendBatchSignal: kotlinx.coroutines.flow.StateFlow<Long>? get() = null
    val inputEpoch: Long? get() = null
    val frontendFailure: CaptureFrontendFailure? get() = null
    fun drainFrontendBatches(): List<CaptureFrontendBatch> = emptyList()
    /** Null preserves the legacy stop/getter path. Open implementations freeze ownership atomically. */
    fun stopAndSnapshot(): CaptureCompletion? = null
    /** Continuous processed streaming ownership, without ordinary whole-turn retention. */
    fun beginStreamingInput(): CaptureStreamingInput? = null
    fun endStreamingInput() = Unit
    fun abortInput() = stop()
    fun detectAuxiliarySpeech(event: CaptureFrontendBatch, purpose: com.autovoice.audiofrontend.VadPurpose): Boolean = false
    val pcmBlocks: SharedFlow<ByteArray>
    val rawPcmBlocks: SharedFlow<ByteArray>
    val vadEvents: SharedFlow<VadEvent>
    val vadAvailable: Boolean
    val openMicBargeInAvailable: Boolean

    fun startMonitoring(): Boolean
    fun stopMonitoring()
    fun setOpenMicBargeInListening(enabled: Boolean)
    fun setFollowUpListening(enabled: Boolean)
    fun detectOpenMicBargeIn(block: ByteArray): Boolean
    fun detectFollowUpSpeech(block: ByteArray): Boolean
    fun start(includeBargeInPreRoll: Boolean = false): Boolean
    fun stop()
    fun finishProcessedAudio(): ByteArray
    fun finishSegments(): List<ByteArray>
}
