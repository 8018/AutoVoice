package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetryEvent;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.http.converter.HttpMessageNotReadableException;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 链路数据平台 HTTP 端点（{@code /api/telemetry}，同进程同端口）：
 * <ul>
 *   <li>{@code POST /round}：端侧轮次事件包（整包入库 + SSE 推摘要）</li>
 *   <li>{@code POST /events}：tts-server 事件转发（body {@code {utteranceId, events[]}}，
 *       逐条 record——Task 5 TtsTelemetryForwarder 调用）</li>
 *   <li>{@code POST /audio}：PCM multipart 上传（加 WAV 头落盘）</li>
 *   <li>{@code GET /rounds} / {@code GET /rounds/{utteranceId}}：列表 / 单轮明细</li>
 *   <li>{@code GET /stream}：SSE，新轮次入库即推 round 摘要</li>
 *   <li>{@code GET /audio/{file}}：回放下载（audio/wav）</li>
 * </ul>
 * 禁用（{@code autovoice.telemetry.enabled=false}）时整个模块不装配。
 */
@RestController
@RequestMapping("/api/telemetry")
@ConditionalOnProperty(prefix = "autovoice.telemetry", name = "enabled",
        havingValue = "true", matchIfMissing = true)
public class TelemetryController implements AutoCloseable {

    static final long MAX_AUDIO_UPLOAD_BYTES = 1_920_000L;
    static final int MAX_EVENTS_PER_REQUEST = 512;

    /** /events 转发 body（Task 5）：{utteranceId, events[]}；新发送方可附 sessionId/recordId。 */
    public record EventBatch(String utteranceId, List<TelemetryEvent> events,
                             String sessionId, String recordId) {
        public EventBatch(String utteranceId, List<TelemetryEvent> events) {
            this(utteranceId, events, null, null);
        }
    }

    /**
     * SSE 发送线程池（daemon）：emitter.send 移到独立线程（review finding 2）——service 的
     * listener 回调在 telemetry 写线程上执行，直接 send 在客户端不读时会阻塞写线程连带
     * 查询卡死；这里只做入队（微秒级），实际 send 由 daemon 线程执行，阻塞只影响发送侧。
     */
    private final ExecutorService sseSender = new ThreadPoolExecutor(
            2, 4, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(256),
            r -> {
                Thread t = new Thread(r, "telemetry-sse-sender");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.AbortPolicy());

    private final TelemetryHttpPorts.Legacy service;

    public TelemetryController(TelemetryHttpPorts.Legacy service) {
        this.service = service;
    }

    @PostMapping("/round")
    public void recordRound(HttpServletRequest request, @RequestBody TelemetryService.DeviceRoundPayload payload) {
        if (payload != null && payload.events() != null && payload.events().size() > MAX_EVENTS_PER_REQUEST) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "too many telemetry events");
        }
        var owner = UploadOwner.from(request);
        service.recordDeviceRound(owner == null ? payload : owner.round(payload));
    }

    /** tts-server 事件转发（独立进程不跨进程写库）：逐条 record，与本地插桩同通道。 */
    @PostMapping("/events")
    public void recordEvents(HttpServletRequest request, @RequestBody EventBatch batch) {
        if (batch == null || batch.utteranceId() == null || batch.utteranceId().isBlank()
                || batch.events() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "utteranceId and events are required");
        }
        if (batch.events().size() > MAX_EVENTS_PER_REQUEST) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "too many telemetry events");
        }
        String batchRecord = batch.recordId() == null || batch.recordId().isBlank()
                ? batch.utteranceId() : batch.recordId();
        if (!batch.utteranceId().equals(batchRecord)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "recordId must match utteranceId");
        }
        var owner = UploadOwner.from(request);
        if (owner != null) {
            service.recordDeviceRound(owner.round(new TelemetryService.DeviceRoundPayload(
                    batch.utteranceId(), batch.sessionId(), null, null, null, null, batch.events(), batchRecord)));
            return;
        }
        for (TelemetryEvent e : batch.events()) {
            if (e == null || NavigationStatistics.HANDSHAKE.equals(e.stage())) continue;
            TelemetryEvent bound = e;
            if (e.sessionId().isBlank() && batch.sessionId() != null && !batch.sessionId().isBlank()
                    || e.recordId().isBlank()) {
                String session = e.sessionId().isBlank()
                        ? (batch.sessionId() == null ? "" : batch.sessionId()) : e.sessionId();
                String record = e.recordId().isBlank() ? batchRecord : e.recordId();
                bound = e.withIdentity(session, record, e.seq());
            }
            service.record(batch.utteranceId(), bound);
        }
    }

    @PostMapping(value = "/audio", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public void uploadAudio(HttpServletRequest request, @RequestParam String utteranceId,
                            @RequestParam("file") MultipartFile file,
                            @RequestParam(required = false) String deviceId) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "file is required");
        }
        if (file.getSize() > MAX_AUDIO_UPLOAD_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "audio exceeds " + MAX_AUDIO_UPLOAD_BYTES + " bytes");
        }
        var owner = UploadOwner.from(request);
        if (owner != null) {
            deviceId = owner.device(deviceId);
            utteranceId = owner.turn(utteranceId);
        }
        service.saveAudio(utteranceId, file.getBytes(), deviceId); // D14b:按设备判定诊断窗口
    }

    /**
     * D14b:开启临时诊断音频采集(按设备、限定时长,到期自动关闭)。
     * 依赖管理令牌鉴权(上传令牌不可用);时长受上限约束。
     */
    @PostMapping("/audio/diagnostic")
    public Map<String, Object> openDiagnosticWindow(@RequestParam String deviceId,
                                                    @RequestParam(defaultValue = "300000")
                                                    long durationMs,
                                                    HttpServletRequest request) {
        if (deviceId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "deviceId is required");
        }
        service.openDiagnosticAudio(deviceId, durationMs);
        audit(request, "OPEN_WINDOW", deviceId, null);
        return Map.of("deviceId", deviceId, "durationMs", durationMs,
                "activeDevices", service.diagnosticAudioDevices());
    }

    /** D14b:关闭指定设备的诊断采集。 */
    @DeleteMapping("/audio/diagnostic")
    public Map<String, Object> closeDiagnosticWindow(@RequestParam String deviceId,
                                                     HttpServletRequest request) {
        service.closeDiagnosticAudio(deviceId);
        audit(request, "CLOSE_WINDOW", deviceId, null);
        return Map.of("deviceId", deviceId, "activeDevices", service.diagnosticAudioDevices());
    }

    @GetMapping("/rounds")
    public List<RoundSummary> rounds(@RequestParam(required = false) String device,
                                     @RequestParam(required = false) Long from,
                                     @RequestParam(required = false) Long to) {
        return service.queryRounds(device, from == null ? 0 : from,
                to == null ? Long.MAX_VALUE : to);
    }

    @GetMapping("/navigation/stats")
    public NavigationStatistics navigationStatistics(@RequestParam(required = false) String device,
                                                     @RequestParam long from, @RequestParam long to) {
        return service.queryNavigationStatistics(device, from, to);
    }

    @GetMapping("/rounds/{utteranceId}")
    public RoundDetail round(@PathVariable String utteranceId) {
        RoundDetail detail = service.queryRound(utteranceId);
        if (detail == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "round not found: " + utteranceId);
        }
        return detail;
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream() {
        SseEmitter emitter = new SseEmitter(0L); // 不超时
        Consumer<RoundSummary> listener = summary -> {
            try {
                sseSender.execute(() -> {
                    try {
                        emitter.send(SseEmitter.event().name("round").data(summary));
                    } catch (IOException ignored) {
                        emitter.complete();
                    }
                });
            } catch (RejectedExecutionException e) {
                emitter.completeWithError(new IllegalStateException("SSE sender overloaded"));
            }
        };
        service.addListener(listener);
        // 面板断开后自移除（review finding 2）：不留滞留 listener
        Runnable detach = () -> service.removeListener(listener);
        emitter.onCompletion(detach);
        emitter.onTimeout(detach);
        emitter.onError(e -> detach.run());
        return emitter;
    }

    @GetMapping("/audio/{file}")
    public ResponseEntity<byte[]> audio(@PathVariable String file, HttpServletRequest request) {
        Optional<byte[]> audio = service.readAudio(file);
        if (audio.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "audio not found: " + file);
        }
        String turnId = file.endsWith(".wav") ? file.substring(0, file.length() - 4) : file;
        audit(request, "READ_AUDIO", null, turnId);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("audio/wav")).body(audio.get());
    }

    private void audit(HttpServletRequest request, String action, String deviceId, String turnId) {
        Object role = request == null ? null : request.getAttribute(TelemetryAuthInterceptor.ROLE_ATTRIBUTE);
        service.auditAudio(action, deviceId, turnId, role == null ? "admin" : String.valueOf(role),
                request == null ? null : request.getRemoteAddr());
    }

    /**
     * 显式 400：JSON 解析失败（HttpMessageNotReadable）、参数缺失/类型错、service 路径
     * 防穿越拒绝（IllegalArgumentException）——仿 TtsController 的显式异常风格，不让
     * 框架默认 500 兜住客户端错误。
     */
    @ExceptionHandler({HttpMessageNotReadableException.class,
            MissingServletRequestParameterException.class,
            MissingServletRequestPartException.class,
            MethodArgumentTypeMismatchException.class,
            IllegalArgumentException.class})
    public ResponseEntity<String> badRequest(Exception ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body("bad request");
    }

    @Override
    public void close() {
        sseSender.shutdownNow();
    }
}
