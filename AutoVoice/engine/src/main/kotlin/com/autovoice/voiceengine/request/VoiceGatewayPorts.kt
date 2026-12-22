package com.autovoice.voiceengine.request

/** 闲聊域长连接：start 后 PCM 可在模型播报期间持续 append。 */
interface RealtimeChatRunner {
    suspend fun startRealtimeChat()
    suspend fun startRealtimeChat(onFailure: () -> Unit, onSpeech: () -> Unit) = startRealtimeChat()
    fun appendRealtimeAudio(pcm: ByteArray)
    fun finishRealtimeChat()
}

/** 普通业务域的一轮实时上行；与持续全双工闲聊相互独立。 */
interface StreamingCloudRunner {
    fun beginStreamingTurn(utteranceId: String, doa: Int = com.autovoice.voiceengine.api.MONO_INPUT_ZONE)
    fun appendStreamingAudio(pcm: ByteArray)
    /** Seal PCM now. Only a successful cloud submission can outlive input revocation. */
    fun finishStreamingTurn(utteranceId: String, submitted: () -> Boolean)
    fun cancelStreamingTurn(utteranceId: String)
    /** Candidate audio has been admitted as a business turn by ASR or final semantic evidence. */
    fun commitStreamingTurn(utteranceId: String) {}
}
