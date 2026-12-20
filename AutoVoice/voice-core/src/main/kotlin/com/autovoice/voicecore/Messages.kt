package com.autovoice.voicecore

import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.ReceiveChannel

/**
 * 槽位值，序列化输出 `{"type":...,"value":...}`，字段名与
 * shared/contracts/intent.schema.json 的 slots.additionalProperties 对齐。
 */
sealed class SlotValue {
    /** schema 中的 type 枚举值：number / enum / string / boolean。 */
    abstract val type: String

    /** schema 中的 value，无 backing field，不参与 Gson 序列化。 */
    abstract val value: Any

    /** 可选单位，字段与 canonical intent 的 slot 结构保持一致。 */
    abstract val unit: String?

    /** `{"type":"number","value":<double>}`，JSON 数字无引号。 */
    data class Number(
        @SerializedName("value") val v: Double,
        override val unit: String? = null,
    ) : SlotValue() {
        override val type: String = "number"
        override val value: Any get() = v
    }

    /** `{"type":"enum","value":"<string>"}`。 */
    data class EnumValue(
        @SerializedName("value") val v: String,
        override val unit: String? = null,
    ) : SlotValue() {
        override val type: String = "enum"
        override val value: Any get() = v
    }

    /** `{"type":"string","value":"<string>"}`。 */
    data class StringValue(
        @SerializedName("value") val v: String,
        override val unit: String? = null,
    ) : SlotValue() {
        override val type: String = "string"
        override val value: Any get() = v
    }

    /** `{"type":"boolean","value":<bool>}`。 */
    data class Bool(
        @SerializedName("value") val v: Boolean,
        override val unit: String? = null,
    ) : SlotValue() {
        override val type: String = "boolean"
        override val value: Any get() = v
    }
}

/**
 * 规范化意图，字段名与 shared/contracts/intent.schema.json 逐字对齐。
 * rawSemantic 为 null 时序列化省略该字段（Gson 默认跳过 null）。
 */
data class Intent(
    val schemaVersion: String,
    val domain: String,
    val intent: String,
    val slots: Map<String, SlotValue>,
    val confidence: Double,
    val source: String,
    val rawSemantic: String? = null,
) {
    /** 未识别意图（兜底路由）标记。 */
    fun isUnknown(): Boolean = intent == INTENT_UNKNOWN

    /**
     * 车窗开关命令（能力分级 2026-08-15）：端侧命令词只负责车窗打开/关闭，
     * 端云仲裁器收到此意图直接胜出，不等云端超时。
     */
    fun isWindowPower(): Boolean =
        domain == "window" && (intent == "power_on" || intent == "power_off")

    /** Explicit local dialogue exit. It is a control command, not an LLM conversation reply. */
    fun isDialogueExit(): Boolean = domain == "conversation" && intent == "exit_dialogue"

    /** Local hard-rule candidates enter the arbiter FIFO immediately. */
    // BEGIN generated operations
    fun isImmediateLocalCommand(): Boolean =
        (domain == "window" && intent == "power_on") ||
        (domain == "window" && intent == "power_off") ||
        (domain == "conversation" && intent == "exit_dialogue") ||
        (domain == "navigation" && intent == "stop_navigation")
    // END generated operations

    fun isNavigationStop(): Boolean = domain == "navigation" && intent == "stop_navigation"

    companion object {
        /** Exact utterances shared by offline recognition and adopted navigation input. */
        val STOP_NAVIGATION_COMMANDS = setOf("退出导航", "停止导航", "关闭导航", "结束导航")
        const val INTENT_UNKNOWN = "unknown"
        /** 旧协议未携带 source 时的诊断值；不参与路由、仲裁或轮次判断。 */
        const val SOURCE_UNSPECIFIED = "protocol.unspecified"

        /** 构造一个未识别意图（domain 传递用户领域，其余字段为约定兜底值）。 */
        fun unknown(domain: String): Intent =
            Intent(
                schemaVersion = "1.0",
                domain = domain,
                intent = INTENT_UNKNOWN,
                slots = emptyMap(),
                confidence = 1.0,
                source = "builtin.unknown",
                rawSemantic = null,
            )
    }
}

/**
 * 网关下行回复。网关下发的音频回复统一 [AudioReply]（云端 TTS 后 kind 恒为 audio，
 * intent 存在时附带，供执行器消费）；intent 为 null 时序列化省略该字段。
 *
 * [asrText]（Task 61）：云端 ASR 识别文本，随 reply 下行——端侧云端胜出时据此把
 * 语义结果里的识别文本写进识别区；本地胜出时该字段为空（不覆盖本地识别文本）。
 */
sealed class Reply {
    /** 网关 payload 中的 kind 字段。 */
    abstract val kind: String

    /** 云端 ASR 识别文本（无则空串，本地胜出/未携带时不覆盖识别区）。 */
    abstract val asrText: String
}

/** Opaque, final wire response. Interpretation waits for arbitration. */
class ProposalReply(val frame: GatewayMessage, override val asrText: String = "") : Reply() {
    override val kind: String = "navigation"
}

/** 纯文本回复。 */
data class TextReply(
    val text: String,
    override val asrText: String = "",
    val speakText: String = text,
) : Reply() {
    override val kind: String = "text"
}

/** 音频回复（云端 TTS 下行）。 */
data class AudioReply(
    val mime: String,
    val data: ByteArray,
    val speakText: String = "",
    val intent: Intent? = null,
    override val asrText: String = "",
    /** D07a 服务端签发的动作身份(音频+动作组合回复同样携带)。 */
    val actionId: String = "",
    /** D14c 动作身份的支持窗口截止(毫秒);0 = 未携带(旧服务端)。 */
    val actionExpiresAtMs: Long = 0L,
) : Reply() {
    override val kind: String = "audio"
}

/** 流式音频结束元数据；Intent 只在完整流结束后执行。 */
data class AudioStreamEnd(
    val speakText: String = "",
    val intent: Intent? = null,
    val asrText: String = "",
)

/**
 * 云端流式 PCM 候选。收到 start 即可进入端侧仲裁；只有云端胜出后消费 [chunks]。
 * 分片固定使用 [sampleRate]/[channels]/[encoding] 描述的格式。
 */
data class StreamingAudioReply(
    val mime: String,
    val sampleRate: Int,
    val channels: Int,
    val encoding: String,
    val chunks: ReceiveChannel<ByteArray>,
    val completion: Deferred<AudioStreamEnd>,
    override val asrText: String = "",
) : Reply() {
    override val kind: String = "audio_stream"
}

/** 意图执行回复（供端侧执行器消费）。 */
data class ActionReply(
    val intent: Intent,
    val speakText: String,
    override val asrText: String = "",
    /** D07a 服务端签发并落盘的动作身份;客户端执行入口凭此做最终准入与幂等执行。 */
    val actionId: String = "",
    /** D14c 动作身份的支持窗口截止(毫秒);0 = 未携带(旧服务端)。 */
    val actionExpiresAtMs: Long = 0L,
) : Reply() {
    override val kind: String = "action"
}

/** 仲裁器单条决策日志条目（云端 arbitrer 下行 / 端侧记录）。 */
data class DecisionEntry(
    val arbiter: String,
    val route: String,
    val reason: String,
    val utteranceId: String,
    val timestampMs: Long,
)

/** 网关消息信封：type + payload，与 shared/contracts 的网关协议对齐。 */
data class GatewayMessage(
    val type: String,
    val payload: JsonObject,
    val binary: ByteArray? = null,
    @Transient val connectionEpoch: Long = 0L,
)
