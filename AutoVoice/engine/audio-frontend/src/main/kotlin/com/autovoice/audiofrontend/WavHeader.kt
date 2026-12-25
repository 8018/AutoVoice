package com.autovoice.audiofrontend
import com.autovoice.voicecore.audio.*

/**
 * WAV/RIFF 头写入（44 字节，纯函数，JVM 可测）。
 *
 * 布局：`RIFF` + chunkSize(36+data) + `WAVE` + `fmt `(16) + [PCM 编码, 声道数,
 * sampleRate, byteRate, blockAlign, bitsPerSample] + `data` + dataSize，全部小端。
 */
object WavHeader {
    private val defaultFormat = PcmFormat()

    /** 44 字节标准 WAV/RIFF 头（PCM 编码，无扩展 chunk）。 */
    fun write(
        dataSize: Int,
        sampleRate: Int = defaultFormat.sampleRate,
        channels: Int = defaultFormat.channels,
        bitsPerSample: Int = defaultFormat.bitsPerSample,
    ): ByteArray {
        require(dataSize >= 0) { "dataSize must be >= 0, got $dataSize" }
        require(channels > 0 && bitsPerSample % 8 == 0) { "channels=$channels bits=$bitsPerSample" }
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val header = ByteArray(44)
        writeAscii(header, 0, "RIFF")
        writeU32(header, 4, 36L + dataSize) // RIFF chunk 大小 = fmt(24) + data 头(8) + data
        writeAscii(header, 8, "WAVE")
        writeAscii(header, 12, "fmt ")
        writeU32(header, 16, 16) // fmt chunk 大小
        writeU16(header, 20, 1) // 编码 = PCM
        writeU16(header, 22, channels)
        writeU32(header, 24, sampleRate.toLong())
        writeU32(header, 28, byteRate.toLong())
        writeU16(header, 32, blockAlign)
        writeU16(header, 34, bitsPerSample)
        writeAscii(header, 36, "data")
        writeU32(header, 40, dataSize.toLong())
        return header
    }

    private fun writeAscii(b: ByteArray, offset: Int, s: String) {
        s.toByteArray(Charsets.US_ASCII).copyInto(b, offset)
    }

    private fun writeU16(b: ByteArray, offset: Int, v: Int) {
        b[offset] = (v and 0xFF).toByte()
        b[offset + 1] = ((v shr 8) and 0xFF).toByte()
    }

    private fun writeU32(b: ByteArray, offset: Int, v: Long) {
        b[offset] = (v and 0xFF).toByte()
        b[offset + 1] = ((v shr 8) and 0xFF).toByte()
        b[offset + 2] = ((v shr 16) and 0xFF).toByte()
        b[offset + 3] = ((v shr 24) and 0xFF).toByte()
    }

    private fun readU32(b: ByteArray, offset: Int): Long =
        (b[offset].toLong() and 0xFF) or ((b[offset + 1].toLong() and 0xFF) shl 8) or
            ((b[offset + 2].toLong() and 0xFF) shl 16) or ((b[offset + 3].toLong() and 0xFF) shl 24)

    /**
     * 校验并修复 wav 头尺寸字段。DashScope sambert 返回的 wav RIFF chunkSize/dataSize
     * 声明 ~2GB（0x7FFFFFFF 附近）而实际仅几十 KB，MediaPlayer 按头读到 EOF 提前截断
     * （播"好的"就断）。标准 44 字节头按实际数据长度重写两字段；非标准/非 wav 原样返回。
     */
    fun fix(data: ByteArray): ByteArray {
        fun asciiAt(off: Int, expect: String): Boolean =
            data.size >= off + expect.length && String(data, off, expect.length, Charsets.US_ASCII) == expect
        if (data.size < 44 || !asciiAt(0, "RIFF") || !asciiAt(8, "WAVE") || !asciiAt(36, "data")) {
            return data
        }
        val dataSize = data.size - 44L
        if (dataSize == readU32(data, 40)) return data // 头已正确，原样
        val fixed = data.copyOf()
        writeU32(fixed, 4, 36L + dataSize) // RIFF chunkSize = fmt(24) + data 头(8) + data
        writeU32(fixed, 40, dataSize)
        return fixed
    }
}
