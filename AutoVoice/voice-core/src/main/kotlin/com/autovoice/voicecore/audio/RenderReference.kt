package com.autovoice.voicecore.audio

/** Capture/render positions count real samples, never DSP padding. */
data class PcmFormat(val sampleRate: Int = 16000, val channels: Int = 1, val bitsPerSample: Int = 16)

data class RenderReferenceFrame(val playbackId: Long, val startSample: Long, val timestampNanos: Long,
    val pcm: ByteArray, val format: PcmFormat = PcmFormat(), val validSamples: Int = pcm.size / 2)
interface RenderReferenceSink {
    /** False explicitly rejects a stale, overflowing or unusable reference. */
    fun acceptRender(frame: RenderReferenceFrame): Boolean
    fun invalidateRender(playbackId: Long)
}
