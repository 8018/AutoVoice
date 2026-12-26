package com.autovoice.server.ttsserver;

import com.autovoice.server.safety.ContentSafety;

import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.dialogue.TtsProvider;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.contracts.telemetry.TelemetryStages;

import java.util.Base64;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * TTS 服务内部端点（M4）：{@code POST /tts}，body {@code {text, sessionId}} →
 * {@code {mime, dataBase64}}。仅供接入网关的 RemoteTtsProvider 调用（内部协议进 runbook，
 * 不进对外设备契约）。缺 text → 400；合成失败 → 500（网关按 TTS_FAILED 语义降级文本回复）。
 */
@RestController
public class TtsController {

    /** 请求体；sessionId 可空（网关总是带，供日志/未来统计）；utteranceId 可空（链路插桩，Task 5）。 */
    public record TtsRequest(String text, String sessionId, String utteranceId) {
    }

    public record TtsResponse(String mime, String dataBase64) {
    }

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(TtsController.class);

    private final TtsProvider tts;
    private final TelemetryRecorder recorder;

    public TtsController(TtsProvider tts, TelemetryRecorder recorder) {
        this.tts = tts;
        this.recorder = recorder;
    }

    // Length-prefixed PCM. A zero length is the success marker, EOF alone is a failure.
    @PostMapping("/tts/stream")
    public void stream(@RequestBody TtsRequest request, jakarta.servlet.http.HttpServletResponse response)
            throws java.io.IOException {
        if (request.text() == null || request.text().isBlank() || request.text().length() > 500)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        if (!(tts instanceof TtsProvider.Streaming streaming))
            throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED);
        response.setContentType("application/octet-stream");
        var out = new java.io.DataOutputStream(response.getOutputStream());
        streaming.streamPcm(reviewed(request.text()), new SessionContext(request.sessionId() == null ? "" : request.sessionId(), null, null),
                request.utteranceId() == null ? "" : request.utteranceId(), bytes -> {
                    try {
                        for (int start = 0; start < bytes.length; start += TtsProvider.Streaming.MAX_FRAME_BYTES) {
                            int size = Math.min(bytes.length - start, TtsProvider.Streaming.MAX_FRAME_BYTES);
                            out.writeInt(size);
                            out.write(bytes, start, size);
                        }
                        out.flush();
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
        out.writeInt(0);
        out.flush();
    }

    private static String reviewed(String text) {
        return ContentSafety.blocked("tts", text) ? ContentSafety.REFUSAL : text;
    }

    @PostMapping("/tts")
    public TtsResponse synthesize(@RequestBody TtsRequest request) {
        if (request == null || request.text() == null || request.text().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "text is required");
        }
        String utteranceId = request.utteranceId() == null ? "" : request.utteranceId();
        // 架构变更（缓存移回端侧）：tts_play_request / tts_cache_check/hit/miss 由端侧记录，
        // 服务器只发合成事件——合成成败由 AliyunTtsProvider 记 tts_synth_request/ok/failed。
        try {
            String text = reviewed(request.text());
            Reply reply = tts.synthesize(text,
                    new SessionContext(request.sessionId() == null ? "" : request.sessionId(), null, null),
                    utteranceId);
            if (reply == null || reply.data() == null || reply.data().length == 0) {
                LOG.warn("TTS synthesize produced no audio");
                recorder.record(utteranceId, TelemetryStages.TTS_SYNTH_FAILED, "error",
                        Map.of("text", text, "error", "synthesize produced no audio"));
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "synthesize produced no audio");
            }
            return new TtsResponse(reply.mime() == null ? "audio/wav" : reply.mime(),
                    Base64.getEncoder().encodeToString(reply.data()));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (RuntimeException e) {
            // 合成失败（网络/服务端拒绝）：AliyunTtsProvider 已记 tts_synth_failed，不重复；
            // 网关按 TTS_FAILED 语义降级文本回复
            LOG.warn("TTS synthesize failed: {}", String.valueOf(e.getMessage()));
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "tts synthesize failed: " + e.getMessage());
        }
    }
}
