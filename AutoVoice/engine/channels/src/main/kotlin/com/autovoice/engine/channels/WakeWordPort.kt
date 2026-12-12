package com.autovoice.engine.channels

/** 唤醒 SDK 只观察共享原始 PCM，不拥有麦克风。 */
interface WakeWordPort : AutoCloseable {
    val keyword: String
    fun initialize()
    fun arm()
    fun accept(pcm: ByteArray)
    fun pause()
    fun disarm()
}
