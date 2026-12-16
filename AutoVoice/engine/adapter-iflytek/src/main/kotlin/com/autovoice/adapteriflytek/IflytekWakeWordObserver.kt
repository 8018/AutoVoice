package com.autovoice.adapteriflytek

import android.content.Context
import android.util.Log
import com.autovoice.voicecore.health.ComponentError
import com.autovoice.voicecore.health.ComponentInitializationException
import com.autovoice.voicecore.health.ErrorCode
import com.iflytek.aikit.core.AiAudio
import com.iflytek.aikit.core.AiHandle
import com.iflytek.aikit.core.AiHelper
import com.iflytek.aikit.core.AiListener
import com.iflytek.aikit.core.AiRequest
import com.iflytek.aikit.core.AiResponse
import com.iflytek.aikit.core.AiStatus
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 讯飞离线唤醒 PCM 观察者（IVW，能力 [ABILITY_ID]）。本类不创建 AudioRecord，只消费
 * App 唯一录音流分发出的 16k/16bit/mono PCM；因此可与 VAD、降噪和 ASR 安全共享麦克风。
 */
class IflytekWakeWordObserver(
    private val appId: String,
    private val apiKey: String,
    private val apiSecret: String,
    private val keywords: List<String> = listOf(DEFAULT_KEYWORD, "你好麦麦"),
    private val workDir: String = DEFAULT_WORK_DIR,
    onWake: (String) -> Unit,
    onError: (Throwable) -> Unit = {},
) : AutoCloseable {
    val keyword get() = keywords.first()
    internal val thresholds = keywords.indices.joinToString("|") { "0 $it:800" }

    internal fun matchedKeyword(payload: String): String =
        keywords.firstOrNull { payload.contains(it) } ?: keyword

    @Volatile private var wakeCallback: ((String) -> Unit)? = onWake
    @Volatile private var errorCallback: ((Throwable) -> Unit)? = onError
    @Volatile private var closed = false
    @Volatile
    private var initialized = false

    @Volatile
    private var handle: AiHandle? = null

    private var firstFrame = true
    private var hasWrittenAudio = false
    @Volatile private var needsEnd = false
    private val armed = AtomicBoolean(false)
    private val wakeDelivered = AtomicBoolean(false)

    @Synchronized
    fun init(context: Context) {
        check(!closed) { "wake observer released" }
        if (initialized) return
        try {
            IflytekAiKitRuntime.ensureInitialized(context, appId, apiKey, apiSecret, workDir) {
                AiHelper.getInst().registerListener(ABILITY_ID, listener)
            }
        } catch (error: RuntimeInitializationException) {
            if (error.componentError.code == com.autovoice.voicecore.health.ErrorCode.SDK_CREDENTIALS_MISSING) throw IllegalStateException(NOT_CONFIGURED_MSG)
            throw error
        }
        if (closed) throw java.util.concurrent.CancellationException("wake observer released during initialization")
        initialized = true
    }

    /** 装载唤醒词并启用观察；可在每轮结束后重复调用。 */
    @Synchronized
    fun arm() {
        check(!closed) { "wake observer released" }
        check(initialized) { "$NOT_CONFIGURED_MSG（尚未初始化）" }
        // IVW 是持续会话：命中一次后官方 demo 仍复用同一个 handle。业务轮次期间只暂停
        // 喂帧，重新布防时恢复该会话，避免 end/start 触发 SDK 10005 状态冲突。
        // AudioRecord 可能因 Activity 退后台而被释放；恢复后的首块必须重新标 BEGIN，
        // 不能把跨录音会话的断流数据当作 CONTINUE 继续写入。
        if (needsEnd) disarm()
        if (handle != null) {
            firstFrame = true
            wakeDelivered.set(false)
            armed.set(true)
            return
        }
        ensureResources()
        ensureKeywordFile()
        // IVWActivity loads the same key_word slot on every start. It remains owned by
        // the shared SDK runtime across handles; unloading it here also affects the next start.
        val custom = AiRequest.builder()
            .customText(DATA_TYPE, keywordPath(), 0)
            .build()
        var result = AiHelper.getInst().loadData(ABILITY_ID, custom)
        if (result != 0) throw ComponentInitializationException("IVW loadData", result)
        result = AiHelper.getInst().specifyDataSet(ABILITY_ID, DATA_TYPE, intArrayOf(0))
        if (result != 0) throw ComponentInitializationException("IVW specifyDataSet", result)

        val request = AiRequest.builder()
            .param("wdec_param_nCmThreshold", thresholds)
            .param("gramLoad", true)
            .build()
        val newHandle = AiHelper.getInst().start(ABILITY_ID, request, null)
        if (!newHandle.isSuccess) {
            throw ComponentInitializationException("IVW start", newHandle.code)
        }
        firstFrame = true
        wakeDelivered.set(false)
        hasWrittenAudio = false
        handle = newHandle
        armed.set(true)
    }

    /** 接收共享录音流的一块 PCM；未 arm 或已经命中时为 no-op。 */
    @Synchronized
    fun accept(pcm: ByteArray) {
        val current = handle ?: return
        if (pcm.isEmpty() || !armed.get() || wakeDelivered.get()) return
        val audio = AiAudio.get("wav")
            .data(pcm)
            .status(if (firstFrame) AiStatus.BEGIN else AiStatus.CONTINUE)
            .valid()
        val result = AiHelper.getInst().write(AiRequest.builder().payload(audio).build(), current)
        if (result != 0) throw IllegalStateException("讯飞离线唤醒 write 失败 code=$result")
        firstFrame = false
        hasWrittenAudio = true
    }

    /** 业务语音轮次期间暂停喂帧；保留 IVW 原生会话供下一轮直接恢复。 */
    fun pause() {
        armed.set(false)
    }

    /**
     * 完整结束 IVW 会话；仅用于退后台、错误恢复或组件销毁。
     *
     * AIKit 的录音范例要求先写一帧 [AiStatus.END] 再调用 `end(handle)`。如果直接
     * `end`，调用虽然可能返回成功，能力内部却仍停留在执行态，后续 `start` 会持续
     * 返回 10005，直到进程重启。
     */
    @Synchronized
    fun disarm() {
        armed.set(false)
        val current = handle
        if (current != null) {
            needsEnd = true
            val result = finishWakeSession(hasWrittenAudio, write = { status ->
                val frame = AiAudio.get("wav").data(ByteArray(END_FRAME_BYTES)).status(status).valid()
                AiHelper.getInst().write(AiRequest.builder().payload(frame).build(), current)
            }, end = { AiHelper.getInst().end(current) }, report = { stage, code ->
                Log.i("IflytekWakeWord", "IVW close $stage code=$code hadAudio=$hasWrittenAudio")
            })
            if (result != 0) throw ComponentInitializationException("IVW end", result)
            handle = null
            hasWrittenAudio = false
            needsEnd = false
        }
        firstFrame = true
        wakeDelivered.set(false)
    }

    override fun close() {
        closed = true
        wakeCallback = null;errorCallback = null
        disarm()
    }

    /** 写入 SDK 需要的 UTF-8 唤醒词文件；资源模型仍按官方布局放在 workDir/ivw。 */
    fun ensureKeywordFile() {
        val file = File(keywordPath())
        file.parentFile?.mkdirs()
        val expected = keywords.joinToString("") { "$it;\n" }
        if (runCatching { file.readText(Charsets.UTF_8) }.getOrNull() != expected) {
            // SDK 会生成 keyword.bin；文本变化时必须删除旧缓存，否则仍可能匹配旧词。
            File(file.parentFile, KEYWORD_CACHE_FILE).delete()
            file.writeText(expected, Charsets.UTF_8)
        }
    }

    private fun ensureResources() {
        val resourceDir = File(workDir, RESOURCE_DIR)
        val missing = REQUIRED_MODELS.filter { !File(resourceDir, it).isFile }
        if (!resourceDir.isDirectory || missing.isNotEmpty()) {
            throw ComponentInitializationException(
                ComponentError(ErrorCode.RESOURCE_MISSING),
                "$NOT_CONFIGURED_MSG，缺少资源：${missing.joinToString()}。" +
                    "请把 SDK resource/ivw 推送到 ${workDir.trimEnd('/')}/ivw/",
            )
        }
    }

    private fun keywordPath(): String =
        "${workDir.trimEnd('/')}/$RESOURCE_DIR/$KEYWORD_FILE"

    private fun checkCredentials() {
        if (appId.isBlank() || apiKey.isBlank() || apiSecret.isBlank()) {
            throw IllegalStateException(NOT_CONFIGURED_MSG)
        }
    }

    private val listener = object : AiListener {
        override fun onResult(handleID: Int, outputData: List<AiResponse>?, usrContext: Any?) {
            val wake = outputData.orEmpty().firstOrNull {
                it.key == WAKE_RESULT_KEY && it.value?.isNotEmpty() == true
            }
            if (wake != null && armed.compareAndSet(true, false) && wakeDelivered.compareAndSet(false, true)) {
                wakeCallback?.invoke(matchedKeyword(wake.value!!.toString(Charsets.UTF_8)))
            }
        }

        override fun onEvent(i: Int, i1: Int, list: List<AiResponse>?, o: Any?) = Unit

        override fun onError(i: Int, i1: Int, s: String?, o: Any?) {
            if (closed) return
            armed.set(false)
            wakeDelivered.set(true)
            // The error callback does not relinquish ownership of the native handle.
            needsEnd = handle != null
            errorCallback?.invoke(IllegalStateException(s ?: "讯飞离线唤醒失败 code=$i1"))
        }
    }

    companion object {
        const val ABILITY_ID = "e867a88f2"
        const val DEFAULT_KEYWORD = "小麦小麦"
        const val DEFAULT_WORK_DIR = "/sdcard/iflytek/"
        const val NOT_CONFIGURED_MSG = "讯飞离线唤醒 SDK 未配置"

        private const val DATA_TYPE = "key_word"
        /** 官方录音 demo 的尾帧大小；16 kHz/16-bit/mono 下为 40 ms 静音。 */
        private const val END_FRAME_BYTES = 1_280
        private const val RESOURCE_DIR = "ivw"
        private const val KEYWORD_FILE = "keyword.txt"
        private const val KEYWORD_CACHE_FILE = "keyword.bin"
        private const val WAKE_RESULT_KEY = "func_wake_up"
        val REQUIRED_MODELS = listOf("IVW_GRAM_1", "IVW_KEYWORD_1", "IVW_MLP_1", "IVW_FILLER_1")
    }
}


/** Keep the vendor BEGIN/END sequence even when capture closes before its first PCM callback. */
internal fun finishWakeSession(
    hasAudio: Boolean,
    write: (AiStatus) -> Int,
    end: () -> Int,
    report: (String, Int) -> Unit,
): Int {
    // The native end still owns the handle when a boundary write fails.
    fun boundary(status: AiStatus) {
        try {
            report(status.toString(), write(status))
        } catch (e: Exception) {
            Log.w("IflytekWakeWord", "IVW close $status failed", e)
        }
    }
    if (!hasAudio) boundary(AiStatus.BEGIN)
    boundary(AiStatus.END)
    return end().also { report("end", it) }
}
