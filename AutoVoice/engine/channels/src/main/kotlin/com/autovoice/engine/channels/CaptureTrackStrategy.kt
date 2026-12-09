package com.autovoice.engine.channels

import com.autovoice.audiofrontend.capture.RecordingCapture

/**
 * 采集路由双轨策略抽象：将旧流式采集（iflytek）与批次前端采集（open）的差异从 MicrophoneRouter
 * 中隔离出来，消除散落的 `capture.frontendBatchSignal != null` 分支判断。
 */
internal sealed interface CaptureTrackStrategy {
    /** 是否通过处理后批次信号驱动（true = Open 批次管线，false = Legacy 流式管线）。 */
    val usesBatchSignal: Boolean

    /** 启动实时闲聊采集时分配输入代次；返回 Pair(成功标志, inputEpoch?)。 */
    fun beginChatInput(capture: RecordingCapture): Pair<Boolean, Long?>

    /** 结束实时闲聊采集时停止对应底层输入。 */
    fun endChatInput(capture: RecordingCapture)

    /** 原始 PCM 块到达时，在闲聊模式下是否直接转发给实时闲聊上行。 */
    fun shouldForwardRawBlockToChat(): Boolean

    /** 原始 PCM 块到达时，在空闲状态下是否由原始块触发辅助 VAD（Open 渠道走批次观测，不走原始块）。 */
    fun shouldDetectAuxiliaryOnRawBlock(): Boolean

    /** 停止本轮录音时，是否在 stop() 前重置云端流闸门（Legacy 在 stop 前重置；Open 需先吐完 tail 再重置）。 */
    fun resetCloudGateBeforeStop(): Boolean

    /** 唤醒轮次收到 VAD SpeechEnd 时，是否延迟到当前批次排空后再 stopTurn。 */
    fun deferWakeStopUntilBatchDrain(): Boolean

    companion object {
        fun forCapture(capture: RecordingCapture): CaptureTrackStrategy =
            if (capture.frontendBatchSignal != null) OpenBatchCaptureStrategy else LegacyStreamCaptureStrategy
    }
}

internal data object LegacyStreamCaptureStrategy : CaptureTrackStrategy {
    override val usesBatchSignal: Boolean = false
    override fun beginChatInput(capture: RecordingCapture): Pair<Boolean, Long?> = true to null
    override fun endChatInput(capture: RecordingCapture) = capture.stop()
    override fun shouldForwardRawBlockToChat(): Boolean = true
    override fun shouldDetectAuxiliaryOnRawBlock(): Boolean = true
    override fun resetCloudGateBeforeStop(): Boolean = true
    override fun deferWakeStopUntilBatchDrain(): Boolean = false
}

internal data object OpenBatchCaptureStrategy : CaptureTrackStrategy {
    override val usesBatchSignal: Boolean = true
    override fun beginChatInput(capture: RecordingCapture): Pair<Boolean, Long?> {
        val owner = capture.beginStreamingInput() ?: return false to null
        return true to owner.inputEpoch
    }

    override fun endChatInput(capture: RecordingCapture) = capture.endStreamingInput()
    override fun shouldForwardRawBlockToChat(): Boolean = false
    override fun shouldDetectAuxiliaryOnRawBlock(): Boolean = false
    override fun resetCloudGateBeforeStop(): Boolean = false
    override fun deferWakeStopUntilBatchDrain(): Boolean = true
}
