package com.autovoice.tts.android

import com.autovoice.tts.AudioPlayer
import com.autovoice.tts.PlaybackIdentity

import com.autovoice.audiofrontend.WavHeader
import android.content.Context
import android.media.MediaPlayer
import android.media.AudioAttributes
import android.media.AudioTrack
import android.util.Log
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.StreamingAudioReply
import java.io.File
import kotlinx.coroutines.CancellationException

/**
 * 音频回复播放器（MediaPlayer + 临时 wav 文件）。
 *
 * - 下行 [AudioReply] 若是原始 PCM（audio/pcm|L16|raw）→ 补 44 字节 wav 头写临时文件；
 *   已是 wav/mpeg 等 → 原样写文件，MediaPlayer 自解析。
 * - 播放完成回调 [onCompleted]（供 Task 19/20 状态机）；失败静默降级：
 *   所有异常捕获后 Log.w + [onError]，不抛到 UI。
 * - 播放事件回调 [onPlayEvent]（T7 数据平台插桩，默认 no-op）：stage =
 *   `start` / `completed` / `failed` / `interrupted`，level = info / error / warn，
 *   payload 含 bytes/mime/error 等；装配方（VoiceEngineFactory.create）接到
 *   telemetry.record(tts_play)，enabled=false 时整体零影响。
 * - 临时文件在播放完成/失败/stop 后删除。
 */
class TtsPlayer(
    private val context: Context,
    private val onCompleted: (() -> Unit)? = null,
    private val onError: ((Throwable) -> Unit)? = null,
    private val onSpeakText: (String) -> Unit = {},
    private val onPlayEvent: (stage: String, level: String, payload: Map<String, Any?>) -> Unit =
        { _, _, _ -> },
) : AudioPlayer {

    @Volatile
    private var player: MediaPlayer? = null

    @Volatile
    private var streamPlayer: AudioTrack? = null

    @Volatile
    private var currentFile: File? = null

    /** 播放代次：stop()/新 play() 使旧代次回调失效。 */
    private var playToken = 0
    private var playbackIdentity = PlaybackIdentity("")

    /** 播放中标志（回声抑制：播报期间按录音 → 端侧丢弃本轮，防扬声器回声被 ASR 当指令）。 */
    @Volatile
    private var isPlayingFlag = false

    /** 最近一次播放结束时刻（毫秒）：播完即刻按住会录到残留回声，短窗口内同样抑制）。 */
    @Volatile
    private var lastPlayEndMs = 0L

    /** 播报中（含刚播完的短回声窗口）？[windowMs] 内新发声被视为可能混入残留回声。 */
    fun isSpeaking(windowMs: Long = 0L): Boolean =
        isPlayingFlag || (windowMs > 0L && System.currentTimeMillis() - lastPlayEndMs < windowMs)

    /** 播放一段音频回复；自动中断上一段。失败静默降级。 */
    override fun play(reply: AudioReply) {
        if (reply.speakText.isNotBlank()) onSpeakText(reply.speakText)
        play(reply, PlaybackIdentity(""))
    }

    override fun play(reply: AudioReply, identity: PlaybackIdentity) {
        stop()
        val token = ++playToken
        playbackIdentity = identity
        fun emit(stage: String, level: String, payload: Map<String, Any?>) {
            if (token == playToken) onPlayEvent(stage, level, payload + identity.payload())
        }
        val file = try {
            writeAudioFile(reply)
        } catch (t: Throwable) {
            Log.w(TAG, "write audio file failed, degraded silently", t)
            onError?.invoke(t)
            emit("failed", "error",
                mapOf("result" to "failed", "error" to (t.message ?: t.javaClass.simpleName)))
            return
        }
        if (token != playToken) {
            file.delete() // play 期间被 stop()/新 play() 打断
            return
        }
        currentFile = file
        val mp = MediaPlayer()
        player = mp
        Log.i(TAG, "play start: data=${reply.data.size}B mime=${reply.mime} durationMs=${reply.data.size * 1000 / (SAMPLE_RATE_BYTES_PER_SEC)}")
        try {
            mp.setAudioAttributes(TTS_AUDIO_ATTRIBUTES)
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener {
                Log.i(TAG, "play completed: data=${reply.data.size}B")
                emit("completed", "info", mapOf("bytes" to reply.data.size))
                if (token == playToken) onCompleted?.invoke()
                finishPlayback(token, mp)
            }
            mp.setOnErrorListener { _, what, extra ->
                val err = IllegalStateException("MediaPlayer error what=$what extra=$extra")
                Log.w(TAG, "playback failed, degraded silently", err)
                emit("failed", "error", mapOf("result" to "failed", "error" to err.message))
                if (token == playToken) onError?.invoke(err)
                finishPlayback(token, mp)
                true // 事件已消费
            }
            mp.prepare()
            mp.start()
            isPlayingFlag = true
            // T7 评审 M1：start 事件在真正开始播放后发出——prepare/start 抛异常时只有
            // failed 事件，不产生 start+failed 的失真成对
            emit("start", "info", mapOf("bytes" to reply.data.size, "mime" to reply.mime))
        } catch (t: Throwable) {
            Log.w(TAG, "play failed, degraded silently", t)
            emit("failed", "error",
                mapOf("result" to "failed", "error" to (t.message ?: t.javaClass.simpleName)))
            if (token == playToken) onError?.invoke(t)
            finishPlayback(token, mp)
        }
    }

    /** 24k PCM 流式输入：由两级仲裁放行后调用，使用 AudioTrack 边收边播。 */
    override suspend fun playStream(reply: StreamingAudioReply) = playStream(reply, PlaybackIdentity(""))

    override suspend fun playStream(reply: StreamingAudioReply, identity: PlaybackIdentity) {
        require(reply.encoding == "pcm_s16le" && reply.channels == 1) {
            "unsupported stream format: ${reply.encoding}/${reply.channels}ch"
        }
        stop()
        val token = ++playToken
        playbackIdentity = identity
        fun emit(stage: String, level: String, payload: Map<String, Any?>) {
            if (token == playToken) onPlayEvent(stage, level, payload + identity.payload())
        }
        val channelMask = android.media.AudioFormat.CHANNEL_OUT_MONO
        val queriedBuffer = AudioTrack.getMinBufferSize(
            reply.sampleRate,
            channelMask,
            android.media.AudioFormat.ENCODING_PCM_16BIT,
        )
        val minBuffer = queriedBuffer.takeIf { it > 0 } ?: (reply.sampleRate / 2)
        val track = AudioTrack.Builder()
            .setAudioAttributes(TTS_AUDIO_ATTRIBUTES)
            .setAudioFormat(
                android.media.AudioFormat.Builder()
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(reply.sampleRate)
                    .setChannelMask(channelMask)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuffer)
            .build()
        streamPlayer = track
        var bytes = 0L
        try {
            track.play()
            isPlayingFlag = true
            emit("start", "info", mapOf("mime" to reply.mime, "streaming" to true))
            for (chunk in reply.chunks) {
                if (token != playToken) break
                var offset = 0
                while (offset < chunk.size && token == playToken) {
                    val written = track.write(chunk, offset, chunk.size - offset, AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) throw IllegalStateException("AudioTrack.write failed: $written")
                    offset += written
                    bytes += written
                }
            }
            if (token == playToken) {
                reply.completion.await()
                // The last write only queues samples. Don't open follow-up or release early.
                var head = track.playbackHeadPosition
                var progressAt = android.os.SystemClock.elapsedRealtime()
                while (token == playToken && head.toLong() < bytes / 2) {
                    kotlinx.coroutines.delay(10)
                    val next = track.playbackHeadPosition
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (next != head) progressAt = now
                    check(now - progressAt < 3_000) { "AudioTrack drain stalled" }
                    head = next
                }
                if (token != playToken) return
                emit("completed", "info", mapOf("bytes" to bytes, "streaming" to true))
                onCompleted?.invoke()
            }
        } catch (cancelled: CancellationException) {
            if (token == playToken) {
                emit("interrupted", "warn", mapOf("result" to "interrupted", "streaming" to true))
            }
            throw cancelled
        } catch (t: Throwable) {
            if (token == playToken) {
                Log.w(TAG, "stream playback failed", t)
                emit("failed", "error", mapOf("error" to (t.message ?: t.javaClass.simpleName)))
                onError?.invoke(t)
            }
        } finally {
            if (streamPlayer === track) streamPlayer = null
            runCatching { track.stop() }
            runCatching { track.release() }
            if (token == playToken) {
                isPlayingFlag = false
                lastPlayEndMs = System.currentTimeMillis()
            }
        }
    }

    /** 停止播放并释放（幂等）。 */
    override fun stop() {
        if (isPlayingFlag || player != null || streamPlayer != null) {
            Log.i(TAG, "play interrupted by stop()")
            onPlayEvent("interrupted", "warn", mapOf("result" to "interrupted") + playbackIdentity.payload())
        }
        playToken++
        isPlayingFlag = false
        lastPlayEndMs = System.currentTimeMillis()
        val mp = player
        player = null
        val audioTrack = streamPlayer
        streamPlayer = null
        if (mp != null) {
            try {
                if (mp.isPlaying) mp.stop()
            } catch (_: Throwable) {
            }
            try {
                mp.release()
            } catch (_: Throwable) {
            }
        }
        if (audioTrack != null) {
            runCatching { audioTrack.stop() }
            runCatching { audioTrack.release() }
        }
        deleteCurrentFile()
    }

    /** 释放资源（等同 [stop]，幂等）。 */
    fun release() = stop()

    // ------------------------------------------------------------------ 内部

    private fun writeAudioFile(reply: AudioReply): File {
        val file = File.createTempFile("autovoice_tts_", ".wav", context.cacheDir)
        val bytes = if (isRawPcmMime(reply.mime)) {
            // 云端下行原始 PCM → 补 wav 头（16k 单声道 16bit，与录音格式一致）
            WavHeader.write(reply.data.size) + reply.data
        } else if (reply.mime.startsWith("audio/wav")) {
            // DashScope sambert 返回的 wav 头尺寸字段错误（RIFF chunkSize/dataSize 声明
            // ~2GB，实际仅几十 KB，MediaPlayer 读到 EOF 提前截断播报）→ 按实际数据重写头
            WavHeader.fix(reply.data)
        } else {
            // audio/mpeg 等：原样写入，MediaPlayer 自解析
            reply.data
        }
        file.writeBytes(bytes)
        return file
    }

    private fun isRawPcmMime(mime: String): Boolean =
        mime.startsWith("audio/pcm") || mime.startsWith("audio/l16") ||
            mime.startsWith("audio/raw") || mime.startsWith("audio/x-raw")

    /**
     * 播放结束统一收尾（除 [stop] 外的唯一释放点）：
     * - 本代播放（token 匹配）：清空 player/currentFile 并删除临时文件；
     * - 过期回调（token 不匹配，实例已被 [stop]/新 [play] 处理）：只释放本地 mp，
     *   不触碰当前代状态（修复陈旧回调误清新播放的竞态）。
     * [MediaPlayer.release] 幂等（AOSP 对已 release 实例的 reset 异常有捕获），
     * 与 [stop] 并发/重复调用安全。
     */
    private fun finishPlayback(token: Int, mp: MediaPlayer) {
        if (token == playToken) {
            if (player === mp) player = null
            isPlayingFlag = false
            lastPlayEndMs = System.currentTimeMillis()
            deleteCurrentFile()
        }
        try {
            mp.release()
        } catch (_: Throwable) {
        }
    }

    private fun deleteCurrentFile() {
        val file = currentFile
        currentFile = null
        try {
            file?.delete()
        } catch (_: Throwable) {
        }
    }

    private companion object {
        const val TAG = "TtsPlayer"

        /** 助手播报走媒体音量；录音侧语音通信源/AEC 不依赖输出使用通话音量流。 */
        val TTS_AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        /** 音频字节率（16k 单声道 16bit）：估算时长用，MediaPlayer 实际以文件头为准。 */
        const val SAMPLE_RATE_BYTES_PER_SEC = 32_000
    }
}
