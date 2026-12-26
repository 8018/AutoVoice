package com.autovoice.server.contracts.telemetry;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;

/**
 * 链路单阶段事件(D01b 扩展):stage + 时刻 + 级别 + 自由 payload,加上统一上下文字段
 * subject/session/turn/request/configVersion/result/reason。
 *
 * <p>上下文字段缺省为空串;现有存储仅序列化 payload,JSON 形状不变。
 * 字段约定见 {@link TelemetryFields}。</p>
 */
public record TelemetryEvent(
        @JsonProperty("stage") String stage,
        @JsonProperty("tsMs") long tsMs,
        @JsonProperty("level") String level,
        @JsonProperty("payload") Map<String, Object> payload,
        @JsonProperty("subject") String subject,
        @JsonProperty("session") String session,
        @JsonProperty("turn") String turn,
        @JsonProperty("request") String request,
        @JsonProperty("configVersion") String configVersion,
        @JsonProperty("result") String result,
        @JsonProperty("reason") String reason,
        @JsonProperty("sessionId") String sessionId,
        @JsonProperty("recordId") String recordId,
        @JsonProperty("seq") Long seq) {

    @JsonCreator
    public TelemetryEvent {
        payload = payload == null ? Map.of() : com.autovoice.server.contracts.DialogueJson.snapshot(payload);
        subject = subject == null ? "" : subject;
        session = session == null ? "" : session;
        turn = turn == null ? "" : turn;
        request = request == null ? "" : request;
        configVersion = configVersion == null ? "" : configVersion;
        result = result == null ? "" : result;
        reason = reason == null ? "" : reason;
        sessionId = sessionId == null ? "" : sessionId;
        recordId = recordId == null ? "" : recordId;
    }

    /** 兼容构造:历史调用方仅携带 stage/时刻/级别/payload。 */
    public TelemetryEvent(String stage, long tsMs, String level, Map<String, Object> payload) {
        this(stage, tsMs, level, payload, "", "", "", "", "", "", "", "", "", null);
    }

    /** 兼容构造:D01b 统一上下文字段,尚未携带事件身份与单调序号。 */
    public TelemetryEvent(String stage, long tsMs, String level, Map<String, Object> payload,
                          String subject, String session, String turn, String request,
                          String configVersion, String result, String reason) {
        this(stage, tsMs, level, payload, subject, session, turn, request, configVersion,
                result, reason, "", "", null);
    }

    /** Same event with unified round identity and source-local sequence filled in. */
    public TelemetryEvent withIdentity(String sessionId, String recordId, Long seq) {
        return new TelemetryEvent(stage, tsMs, level, payload, subject, session, turn, request,
                configVersion, result, reason, sessionId, recordId, seq);
    }

    /** Same event with a rewritten payload (for example quality labels); identity is preserved. */
    public TelemetryEvent withPayload(Map<String, Object> payload) {
        return new TelemetryEvent(stage, tsMs, level, payload, subject, session, turn, request,
                configVersion, result, reason, sessionId, recordId, seq);
    }
}
