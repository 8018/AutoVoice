package com.autovoice.server.businesscatalog.speech;

import com.autovoice.server.contracts.OnlineAudioSink;

import com.autovoice.server.contracts.AttemptTicket;

/** Realtime 模型的多轮事件出口。每个模型回答各自成对调用 onStart/onComplete。 */
public interface RealtimeChatSink extends OnlineAudioSink {

    /** Per-answer hold in billionths of CNY, shared by admission and the stream guard. */
    long RESPONSE_RESERVATION_NANOS = 1_500_000_000L;

    /** Invited sessions require a separate reservation for each automatic VAD response.
     * Called on a provider worker, never on the transport writer. */
    default boolean metered() { return false; }
    default AttemptTicket reserveResponse() { return AttemptTicket.FREE; }

    /** 服务端语义 VAD 检测到用户开始说话；端侧仅停止当前播放，不停止录音或上行。 */
    default void onUserSpeechStarted() {}

    /** Qwen Realtime 输入音频转录；只更新识别框，不参与业务语义仲裁。 */
    default void onUserTranscript(String text, boolean isFinal) {}

    /** 会话因远端关闭或错误结束。 */
    default void onSessionClosed(Throwable error) {}
}
