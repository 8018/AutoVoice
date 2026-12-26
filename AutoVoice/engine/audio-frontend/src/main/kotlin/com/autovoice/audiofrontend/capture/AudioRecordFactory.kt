package com.autovoice.audiofrontend.capture

import android.annotation.SuppressLint
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioRecord
import android.util.Log
import com.autovoice.voicecore.VadConfig
import com.autovoice.voicecore.health.ComponentError
import com.autovoice.voicecore.health.ComponentReporter
import com.autovoice.voicecore.health.ComponentToken
import com.autovoice.voicecore.health.ComponentUpdate
import com.autovoice.voicecore.health.ErrorCode
import kotlinx.coroutines.CancellationException

/**
 * Platform AudioRecord creation and blocking PCM block reader helpers for [AudioRecorder].
 */
@SuppressLint("MissingPermission")
internal fun createPlatformAudioRecord(
    audioSource: Int,
    captureToken: ComponentToken?,
    captureReporter: ComponentReporter,
    tag: String,
): AudioRecord? {
    val minBuffer = AudioRecord.getMinBufferSize(
        AudioFormat.SAMPLE_RATE,
        AndroidAudioFormat.CHANNEL_IN_MONO,
        AndroidAudioFormat.ENCODING_PCM_16BIT,
    )
    val bufferBytes = maxOf(minBuffer, AudioFormat.BLOCK_BYTES * 2)
    return try {
        AudioRecord.Builder()
            // Channel policy selects the capture source; legacy keeps VOICE_COMMUNICATION.
            .setAudioSource(audioSource)
            .setAudioFormat(
                AndroidAudioFormat.Builder()
                    .setSampleRate(AudioFormat.SAMPLE_RATE)
                    .setChannelMask(AndroidAudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AndroidAudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(bufferBytes)
            .build()
    } catch (t: Throwable) {
        if (t is CancellationException || t is VirtualMachineError || t is LinkageError) throw t
        if (t is SecurityException) {
            captureToken?.let {
                captureReporter.report(
                    it,
                    ComponentUpdate.failed(ComponentError(ErrorCode.MIC_PERMISSION_DENIED, retryable = true)),
                )
            }
        }
        Log.w(tag, "AudioRecord creation failed, degraded silently", t)
        null
    }
}

/** 阻塞读满 1024 字节；EOF/错误时返回 false。 */
internal fun readAudioBlockFully(audioRecord: AudioRecord, buf: ByteArray, tag: String): Boolean {
    var offset = 0
    while (offset < buf.size) {
        val n = try {
            audioRecord.read(buf, offset, buf.size - offset)
        } catch (t: Throwable) {
            Log.w(tag, "audio read interrupted (likely stopped), degraded silently", t)
            return false
        }
        if (n <= 0) return false
        offset += n
    }
    return true
}

/** Presence metadata is a config-validation concern; legacy only consumes its historical fields. */
internal fun VadConfig.forProcessingComparison(): VadConfig =
    if (provider == "silero") copy(thresholdProvided = false, aggressiveness = 2) else this

internal fun startPlatformAudioRecord(
    createRecord: () -> AudioRecord?,
    captureToken: ComponentToken,
    captureReporter: ComponentReporter,
    initializationError: (Throwable, ErrorCode) -> ComponentError,
    attachEffects: (Int) -> Unit,
    releaseEffects: () -> Unit,
    tag: String,
): AudioRecord? {
    val audioRecord = try {
        createRecord()
    } catch (error: Throwable) {
        if (error is CancellationException || error is VirtualMachineError || error is LinkageError) throw error
        captureReporter.report(captureToken, ComponentUpdate.failed(initializationError(error, ErrorCode.CAPTURE_OPEN_FAILED)))
        return null
    } ?: run {
        captureReporter.report(captureToken, ComponentUpdate.failed(ComponentError(ErrorCode.CAPTURE_OPEN_FAILED, retryable = true)))
        return null
    }
    return try {
        attachEffects(audioRecord.audioSessionId)
        audioRecord.startRecording()
        audioRecord
    } catch (t: Throwable) {
        if (t is CancellationException || t is VirtualMachineError || t is LinkageError) throw t
        captureReporter.report(captureToken, ComponentUpdate.failed(initializationError(t, ErrorCode.CAPTURE_OPEN_FAILED)))
        Log.w(tag, "AudioRecord.startRecording failed, degraded silently", t)
        audioRecord.release()
        releaseEffects()
        null
    }
}
