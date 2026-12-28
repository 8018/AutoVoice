package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetryEvent;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.contracts.telemetry.TelemetryStages;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * 链路数据平台核心服务（实现 {@link TelemetryRecorder}）：单写线程串行落库
 * （sqlite-jdbc），查询走同一线程保证读写序（调用方同步等待）；SSE 注册监听在
 * recordDeviceRound 完成后推送 round 摘要。
 *
 * <p>装配：enabled 时注册为 Spring bean（{@code autovoice.telemetry.enabled=true}，
 * 默认 true）；禁用时由 TelemetryConfig 提供 {@code NoopTelemetryRecorder}。</p>
 */
@Component
@ConditionalOnProperty(prefix = "autovoice.telemetry", name = "enabled",
        havingValue = "true", matchIfMissing = true)
public class TelemetryService implements TelemetryRecorder, TelemetryHttpPorts.Legacy, AutoCloseable {

    /** 端侧轮次事件包（POST /api/telemetry/round body；聚合列由 service 从 events 推导）。 */
    public record DeviceRoundPayload(String utteranceId, String sessionId, String deviceId,
                                     String source, Long startMs, Long endMs,
                                     List<TelemetryEvent> events, String recordId) {
        /** Legacy seven-field body: recordId falls back to utteranceId. */
        public DeviceRoundPayload(String utteranceId, String sessionId, String deviceId,
                                  String source, Long startMs, Long endMs,
                                  List<TelemetryEvent> events) {
            this(utteranceId, sessionId, deviceId, source, startMs, endMs, events, null);
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(TelemetryService.class);

    private final TelemetryProperties props;
    /** D14b:临时诊断音频窗口(null = 未接线,仅按全局开关判定)。 */
    private volatile com.autovoice.server.telemetry.DiagnosticAudioWindow diagnosticAudioWindow;
    private final LongSupplier clock;
    private final SqliteTelemetryStore store;
    /** v2 writer pipeline; null when the v2 feature switch is off. */
    private final BatchIngestPipeline v2Pipeline;

    private boolean qualityTranscripts;
    private boolean keepDevHistory;

    @Autowired
    void configureRecognition(org.springframework.core.env.Environment env) {
        // 2.0: explicit flag instead of coupling capture rights to a port number.
        qualityTranscripts = props.transcriptCaptureEnabled();
        boolean restrictedDev = env.getProperty("autovoice.telemetry.quality-enabled", Boolean.class, false)
                && env.getProperty("autovoice.telemetry.quality-restricted", Boolean.class, false)
                && !env.matchesProfiles("production", "prod");
        keepDevHistory = restrictedDev && env.getProperty("autovoice.telemetry.keep-dev-history", Boolean.class, false);
        LOG.info("Quality transcript capture={}, scheduled retention cleanup={}", qualityTranscripts, !keepDevHistory);
    }

    QualityQueryService qualityQueries() {
        store.enableQualityReads();
        return new QualityQueryService(store, qualityTranscripts);
    }
    private volatile Thread writerThread;
    private final ExecutorService writer = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(4_096), r -> {
                Thread t = new Thread(r, "telemetry-writer");
                t.setDaemon(true);
                writerThread = t;
                return t;
            }, new ThreadPoolExecutor.AbortPolicy());
    /** 已见 utteranceId（防并发下 record 重复建 round 骨架）。 */
    private final Set<String> knownRounds = ConcurrentHashMap.newKeySet();
    /** Round key → sessionId learned from device round batches, for server-side event enrichment. */
    private final ConcurrentMap<String, String> roundSessions = new ConcurrentHashMap<>();
    /** Round key → deviceId learned from device round batches for v1→v2 adaptation. */
    private final ConcurrentMap<String, String> roundDevices = new ConcurrentHashMap<>();
    private final List<Consumer<RoundSummary>> listeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Spring 装配入口（两个构造器必须显式标记 @Autowired，否则容器无法选择）。 */
    @Autowired
    public TelemetryService(TelemetryProperties props) {
        this(props, System::currentTimeMillis);
    }

    public TelemetryService(TelemetryProperties props, LongSupplier clock) {
        this.props = props;
        this.clock = clock;
        this.qualityTranscripts = props.transcriptCaptureEnabled();
        this.store = new SqliteTelemetryStore(props.dbPath());
        this.store.init();
        this.v2Pipeline = props.v2Enabled() ? new BatchIngestPipeline(props) : null;
        // D14b diagnostic capture is now part of the normal telemetry assembly instead of
        // depending on a test-only setter; RBAC limits its control to admins.
        this.diagnosticAudioWindow = new com.autovoice.server.telemetry.DiagnosticAudioWindow(clock);
    }

    /** The unique v2 pipeline owned by this service; exposed for the HTTP ingest controller bean. */
    BatchIngestPipeline v2Pipeline() {
        return v2Pipeline;
    }

    // ---------- 写入（TelemetryRecorder） ----------

    @Override
    public boolean capturesTranscripts() {
        return props.transcriptCaptureEnabled();
    }

    /**
     * 记录单阶段事件：陌生 utteranceId 首见建 round 骨架（created_ms=now、start_ms=事件时刻），
     * 之后仅插事件行（幂等）。服务端插桩（Task 4 起）与 /events 转发都走这里。
     */
    @Override
    public void record(String utteranceId, TelemetryEvent event) {
        writeEvent(utteranceId, event, null);
    }

    @Override
    public void recordNavigation(String id, TelemetryEvent event, Map<String,String> labels) {
        if (qualityTranscripts && !labels.isEmpty()) {
            var payload = new java.util.LinkedHashMap<>(event.payload());
            payload.put("qualityPlaces", Map.copyOf(labels));
            event = event.withPayload(payload);
        }
        record(id, event);
    }

    @Override
    public void recordRecognition(String utteranceId, TelemetryEvent event, String transcript) {
        writeEvent(utteranceId, event, qualityTranscripts ? transcript : null);
    }

    private void writeEvent(String utteranceId, TelemetryEvent event, String transcript) {
        if (utteranceId == null || utteranceId.isBlank() || event == null) {
            return;
        }
        // Server-side and forwarded events may lack identity fields; bind them to the round key
        // and to the session learned from the matching device batch. seq stays null unless the
        // producer supplied one (no fabricated causal order for legacy events).
        TelemetryEvent normalized = normalizeEvent(event, roundSessions.get(utteranceId), utteranceId);
        // created_ms 表示服务接收事件的时间，不能在异步 writer 真正执行时再读取时钟；
        // 队列拥塞或测试推进时钟都会让保留期起点漂移。
        long receivedAtMs = clock.getAsLong();
        submitV2(transcript == null || transcript.isBlank()
                ? TelemetryV1Adapter.fromServerEvent(utteranceId, normalized,
                    roundSessions.get(utteranceId), roundDevices.get(utteranceId))
                : TelemetryV1Adapter.fromRecognition(utteranceId, normalized, transcript,
                    roundSessions.get(utteranceId), roundDevices.get(utteranceId)));
        submit(() -> {
            if (knownRounds.add(utteranceId)) {
                store.upsertRound(utteranceId,
                        Map.of("created_ms", receivedAtMs, "start_ms", normalized.tsMs()));
            }
            // Task 4 服务端插桩走 record() 路径：关键 stage 补聚合列——纯云端轮次（端侧不上报
            // /round）的决策/识别/LLM/TTS 缓存列不落 NULL，面板决策分布统计有数据
            Map<String, Object> agg = aggregateFromEvent(normalized);
            // No raw transcript in the timeline, general round API or SSE.
            if (transcript != null && !transcript.isBlank() && TelemetryStages.CLOUD_ASR.equals(normalized.stage()))
                agg.put("asr_cloud", transcript);
            if (!agg.isEmpty()) {
                store.upsertRound(utteranceId, agg);
            }
            store.insertEvent(utteranceId, normalized);
        });
    }

    /** 端侧事件包：upsert 聚合行 + 逐条插事件 + SSE 推摘要。 */
    public void recordDeviceRound(DeviceRoundPayload p) {
        ensureOpen();
        if (p == null) throw new IllegalArgumentException("round payload is required");
        String utteranceId = nonBlank(p.utteranceId());
        String recordId = nonBlank(p.recordId());
        if (utteranceId == null && recordId == null) {
            throw new IllegalArgumentException("recordId is required");
        }
        if (utteranceId != null && recordId != null && !utteranceId.equals(recordId)) {
            throw new IllegalArgumentException("recordId must match legacy utteranceId");
        }
        String roundId = recordId != null ? recordId : utteranceId;
        // Normalize and validate synchronously so identity conflicts surface as HTTP 400.
        List<TelemetryEvent> events = new ArrayList<>();
        if (p.events() != null) {
            for (TelemetryEvent e : p.events()) {
                if (e != null) events.add(normalizeEvent(e, p.sessionId(), roundId));
            }
        }
        if (p.sessionId() != null && !p.sessionId().isBlank()) {
            roundSessions.put(roundId, p.sessionId());
        }
        if (p.deviceId() != null && !p.deviceId().isBlank()) {
            roundDevices.put(roundId, p.deviceId());
        }
        long receivedAtMs = clock.getAsLong();
        submitV2(TelemetryV1Adapter.fromDeviceRound(p, events));
        final String key = roundId;
        final String deviceRoundRecordId = roundId;
        submit(() -> {
            Map<String, Object> fields = new HashMap<>();
            if (knownRounds.add(key)) {
                fields.put("created_ms", receivedAtMs);
            }
            putIfNotNull(fields, "session_id", p.sessionId());
            putIfNotNull(fields, "device_id", p.deviceId());
            putIfNotNull(fields, "source", p.source());
            putIfNotNull(fields, "start_ms", p.startMs());
            putIfNotNull(fields, "end_ms", p.endMs());
            fields.putAll(deriveAggregates(events));
            store.upsertRound(deviceRoundRecordId, fields);
            for (TelemetryEvent e : events) {
                if (NavigationStatistics.HANDSHAKE.equals(e.stage())) continue;
                store.insertEvent(deviceRoundRecordId, e);
            }
            RoundDetail detail = store.queryRound(deviceRoundRecordId);
            if (detail != null) {
                for (Consumer<RoundSummary> l : listeners) {
                    l.accept(detail.summary());
                }
            }
        });
    }

    /**
     * PCM（s16le 16k mono）加 44 字节 WAV 头落盘 {audioDir}/{utteranceId}.wav，成功后记
     * audio_path=完整文件名（含 .wav，review finding 3：面板用 audio_path 拼回放 URL，
     * readAudio 原样 resolve）。
     */
    /** D14b:开启诊断音频窗口(未接线时 no-op,由配置决定是否可用)。 */
    public void openDiagnosticAudio(String deviceId, long durationMs) {
        var window = diagnosticAudioWindow;
        if (window == null) {
            LOG.warn("diagnostic audio window not configured; ignoring open request");
            return;
        }
        window.open(deviceId, durationMs);
        LOG.info("diagnostic audio enabled for {} ({}ms)", deviceId,
                Math.min(durationMs, com.autovoice.server.telemetry.DiagnosticAudioWindow.MAX_WINDOW_MS));
    }

    public void closeDiagnosticAudio(String deviceId) {
        var window = diagnosticAudioWindow;
        if (window != null) {
            window.close(deviceId);
        }
    }

    /** Persist a governance audit entry when v2 storage is enabled; harmless no-op otherwise. */
    public void auditAudio(String action, String deviceId, String turnId, String actorRole, String remoteAddr) {
        if (v2Pipeline == null) return;
        try {
            v2Pipeline.auditAudio(action, deviceId, turnId, actorRole, remoteAddr);
        } catch (RuntimeException e) {
            LOG.warn("telemetry audio audit failed: {}", String.valueOf(e.getMessage()));
        }
    }

    public java.util.Set<String> diagnosticAudioDevices() {
        var window = diagnosticAudioWindow;
        return window == null ? java.util.Set.of() : window.activeDevices();
    }

    /** D14b:接线临时诊断窗口(由配置装配)。 */
    public void setDiagnosticAudioWindow(
            com.autovoice.server.telemetry.DiagnosticAudioWindow window) {
        this.diagnosticAudioWindow = window;
    }

    /** D14b:音频目录容量上限判定(超限丢弃新音频,不阻断链路)。 */
    private boolean hasAudioCapacity(int incomingBytes) {
        try {
            Path dir = Path.of(props.audioDir());
            if (!Files.isDirectory(dir)) {
                // 目录尚未创建:仍须遵守本文件自身的大小上限(单条超限同样丢弃)
                return incomingBytes <= props.audioMaxBytes();
            }
            long total;
            try (var files = Files.list(dir)) {
                total = files.filter(Files::isRegularFile).mapToLong(path -> {
                    try {
                        return Files.size(path);
                    } catch (java.io.IOException e) {
                        return 0L;
                    }
                }).sum();
            }
            return total + incomingBytes <= props.audioMaxBytes();
        } catch (Exception e) {
            return true; // 统计失败不阻断(容量是保护性上限,不是正确性约束)
        }
    }

    public void saveAudio(String utteranceId, byte[] pcm) {
        saveAudio(utteranceId, pcm, null);
    }

    /**
     * D14b:原始音频**默认不持久化**;仅当全局开启(非生产默认)或该设备处于临时诊断窗口
     * 时才落盘,并受目录容量上限约束(超限丢弃并记 warn,不阻断识别链路)。
     */
    public void saveAudio(String utteranceId, byte[] pcm, String deviceId) {
        ensureOpen();
        boolean allowed = props.audioPersistEnabled()
                || (diagnosticAudioWindow != null && diagnosticAudioWindow.isEnabledFor(deviceId));
        if (!allowed) {
            return; // 默认不采集:静默跳过,避免每轮产生噪声日志
        }
        if (!hasAudioCapacity(pcm.length)) {
            LOG.warn("telemetry audio capacity reached, dropping audio for {}", utteranceId);
            return;
        }
        String safe = safeFileName(utteranceId);
        byte[] wav = new byte[44 + pcm.length];
        System.arraycopy(wavHeader(pcm.length), 0, wav, 0, 44);
        System.arraycopy(pcm, 0, wav, 44, pcm.length);
        try {
            Files.createDirectories(Path.of(props.audioDir()));
            Files.write(Path.of(props.audioDir()).resolve(safe + ".wav"), wav);
        } catch (IOException e) {
            throw new IllegalStateException("saveAudio failed: " + utteranceId, e);
        }
        submit(() -> store.upsertRound(utteranceId, Map.of("audio_path", safe + ".wav")));
        if (v2Pipeline != null) {
            try {
                v2Pipeline.setAudioPath(utteranceId, safe + ".wav");
            } catch (RuntimeException e) {
                LOG.warn("telemetry v2 audio path update failed: {}", String.valueOf(e.getMessage()));
            }
        }
    }

    /**
     * 读回 WAV 音频（GET /api/telemetry/audio/{file}）：fileName 为 DB audio_path 原值
     * （含 .wav 的消毒后纯文件名，review finding 3 与 saveAudio 的 upsert 一致）；
     * 不存在或非法路径 → Optional.empty。
     */
    public Optional<byte[]> readAudio(String fileName) {
        String safe;
        try {
            safe = safeFileName(fileName);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        Path file = Path.of(props.audioDir()).resolve(safe);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readAllBytes(file));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * 每日 04:03 定时清理（review finding 1）：spec 的 @Scheduled 要求。telemetry 禁用时
     * 本 bean 不注册，调度自然不存在。
     */
    @Scheduled(cron = "0 3 4 * * *")
    public void scheduledCleanup() {
        if (!keepDevHistory) cleanupOld();
    }

    /** 清理超期轮次（created_ms < now - retentionDays）：rounds+events 行联动音频文件删除。 */
    public void cleanupOld() {
        // 清理边界取调用时刻快照，避免 writer 排队期间边界继续向前漂移。
        long cutoff = clock.getAsLong() - (long) props.retentionDays() * 86400000L;
        submit(() -> {
            if (v2Pipeline != null) {
                try {
                    v2Pipeline.cleanupOlderThan(cutoff);
                } catch (RuntimeException e) {
                    LOG.warn("telemetry v2 cleanup failed: {}", String.valueOf(e.getMessage()));
                }
            }
            for (String id : store.deleteOlderThan(cutoff)) {
                knownRounds.remove(id);
                roundSessions.remove(id);
                roundDevices.remove(id);
                try {
                    Files.deleteIfExists(Path.of(props.audioDir()).resolve(safeFileName(id) + ".wav"));
                } catch (IOException | IllegalArgumentException ignored) {
                    // 音频缺失/ID 非法：行已删，文件尽力而为
                }
            }
        });
    }

    // ---------- 查询（与写线程串行，保证读写序） ----------

    public List<RoundSummary> queryRounds(String device, long fromMs, long toMs) {
        return syncQuery(() -> store.queryRounds(device, fromMs, toMs));
    }

    public NavigationStatistics queryNavigationStatistics(String device, long fromMs, long toMs) {
        if (fromMs < 0 || toMs < fromMs || toMs - fromMs > NavigationStatistics.MAX_WINDOW_MS) {
            throw new IllegalArgumentException("navigation statistics require a window of at most 7 days");
        }
        return syncQuery(() -> store.queryNavigationStatistics(device, fromMs, toMs));
    }

    public RoundDetail queryRound(String utteranceId) {
        return syncQuery(() -> store.queryRound(utteranceId));
    }

    // ---------- SSE ----------

    public void addListener(Consumer<RoundSummary> listener) {
        listeners.add(listener);
    }

    /** 移除 SSE 监听（review finding 2：emitter 完成/超时/出错时自移除，防滞留）。 */
    public void removeListener(Consumer<RoundSummary> listener) {
        listeners.remove(listener);
    }

    // ---------- 内部 ----------

    private void submit(Runnable task) {
        if (closed.get()) return;
        try {
            writer.execute(() -> {
                try {
                    task.run();
                } catch (Throwable t) {
                    LOG.warn("telemetry write failed: {}", String.valueOf(t.getMessage()));
                }
            });
        } catch (RejectedExecutionException ignored) {
            LOG.warn("telemetry queue full or closing; dropped one best-effort event");
        }
    }

    /** Best-effort v2 dual write: telemetry must never break voice traffic. */
    private void submitV2(TelemetryEnvelopeV2 envelope) {
        if (v2Pipeline == null || envelope == null || envelope.events() == null
                || envelope.events().isEmpty()) return;
        try {
            v2Pipeline.submit(envelope);
        } catch (RuntimeException e) {
            LOG.warn("telemetry v2 dual-write failed: {}", String.valueOf(e.getMessage()));
        }
    }

    private <T> T syncQuery(Callable<T> task) {
        ensureOpen();
        try {
            return writer.submit(task).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("telemetry query interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("telemetry query failed", cause);
        } catch (RejectedExecutionException e) {
            throw new IllegalStateException("telemetry service is overloaded or closed", e);
        }
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("telemetry service is closed");
    }

    private static void putIfNotNull(Map<String, Object> f, String key, Object value) {
        if (value != null) {
            f.put(key, value);
        }
    }

    private static String nonBlank(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String payloadText(Map<String, Object> payload, String key) {
        Object value = payload.get(key);
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    private static Long payloadSeq(Object value) {
        if (value instanceof Number number) {
            long seq = number.longValue();
            if (seq >= 0 && number.doubleValue() == (double) seq) return seq;
        }
        // The payload map is free-form; an unrelated/non-integer "seq" key is not authoritative.
        return null;
    }

    private static void consistent(String left, String right, String field) {
        if (left != null && right != null && !left.equals(right)) {
            throw new IllegalArgumentException("telemetry " + field + " conflicts with round identity");
        }
    }

    /**
     * Bind an event to its round identity. Top-level event fields win over the mirrored values
     * in {@code payload}; missing values fall back to the round envelope (recordId <- old
     * utteranceId, sessionId <- round sessionId). Non-blank conflicting identities are rejected.
     * seq is only kept when supplied (top-level or payload mirror), never synthesized.
     */
    private static TelemetryEvent normalizeEvent(TelemetryEvent event, String roundSessionId,
                                                 String roundRecordId) {
        Map<String, Object> payload = event.payload();
        String topSession = nonBlank(event.sessionId());
        String topRecord = nonBlank(event.recordId());
        String payloadSession = payloadText(payload, TelemetryFields.SESSION_ID);
        String payloadRecord = payloadText(payload, TelemetryFields.RECORD_ID);
        Long payloadSequence = payloadSeq(payload.get(TelemetryFields.SEQ));
        consistent(topSession, payloadSession, TelemetryFields.SESSION_ID);
        consistent(topRecord, payloadRecord, TelemetryFields.RECORD_ID);
        String roundSession = nonBlank(roundSessionId);
        String session = topSession != null ? topSession : payloadSession != null ? payloadSession : roundSession;
        String record = topRecord != null ? topRecord : payloadRecord != null ? payloadRecord : roundRecordId;
        consistent(session, roundSession, TelemetryFields.SESSION_ID);
        consistent(record, roundRecordId, TelemetryFields.RECORD_ID);
        Long seq = event.seq() != null ? event.seq() : payloadSequence;
        if (seq != null && seq < 0) {
            throw new IllegalArgumentException("telemetry seq must be non-negative");
        }
        if (event.seq() != null && payloadSequence != null && !event.seq().equals(payloadSequence)) {
            throw new IllegalArgumentException("telemetry seq conflicts with payload mirror");
        }
        return event.withIdentity(session == null ? "" : session,
                record == null ? "" : record, seq);
    }

    /**
     * 聚合列推导（recordDeviceRound 用）：取每 stage 末事件的 payload 摘要（route→决策、
     * text→识别/LLM/TTS 文本、result→执行/播放结果、hit→缓存命中）。推导不到（事件缺失/
     * 键缺失）则跳过，对应列保持 NULL。字段映射与 {@link #aggregateFromEvent} 同一套
     * （Task 4 起：record() 与 recordDeviceRound() 两路径共用）。
     */
    private static Map<String, Object> deriveAggregates(List<TelemetryEvent> events) {
        Map<String, Object> f = new HashMap<>();
        if (events != null) {
            for (TelemetryEvent e : events) {
                f.putAll(aggregateFromEvent(e));
            }
        }
        return f;
    }

    /**
     * 单事件 → 聚合列映射（record() 逐事件 upsert 与 recordDeviceRound() 批量推导共用）：
     * cloud_arbiter.route → cloud_decision；LLM.text → llm_reply；CLOUD_ASR.text →
     * asr_cloud；tts_play_request.text → tts_text；tts_cache_hit/miss → tts_cache_hit；
     * 端侧 stage（device_arbiter/local_asr/…）同规则。
     */
    private static Map<String, Object> aggregateFromEvent(TelemetryEvent e) {
        Map<String, Object> f = new HashMap<>();
        if (e == null || e.stage() == null || e.payload() == null) {
            return f;
        }
        Map<String, Object> payload = e.payload();
        switch (e.stage()) {
            case TelemetryStages.DEVICE_ARBITER -> {
                putPayloadValue(f, "local_decision", payload, "route");
                // 失败标红按 final_decision 含 "failed" 判定（面板 isFailedSummary）：
                // 优先取 reason（both_failed 命中标红；cloud_timeout_use_local 本地兜底成功不标红），
                // 无 reason 回退 route（{cloud, local}）
                Object reason = payload.get("reason");
                if (reason != null && !String.valueOf(reason).isBlank()) {
                    putPayloadValue(f, "final_decision", payload, "reason");
                } else {
                    putPayloadValue(f, "final_decision", payload, "route");
                }
            }
            case TelemetryStages.CLOUD_ARBITER -> putPayloadValue(f, "cloud_decision", payload, "route");
            case TelemetryStages.LOCAL_ASR -> putPayloadValue(f, "asr_local", payload, "text");
            case TelemetryStages.CLOUD_ASR -> putPayloadValue(f, "asr_cloud", payload, "text");
            case TelemetryStages.LLM -> putPayloadValue(f, "llm_reply", payload, "text");
            case TelemetryStages.EXECUTE -> putPayloadValue(f, "execute_result", payload, "result");
            case TelemetryStages.TTS_PLAY_REQUEST -> putPayloadValue(f, "tts_text", payload, "text");
            case TelemetryStages.TTS_PLAY_END -> putPayloadValue(f, "playback_result", payload, "result");
            case TelemetryStages.TTS_CACHE_HIT -> f.put("tts_cache_hit", 1);
            case TelemetryStages.TTS_CACHE_MISS -> f.put("tts_cache_hit", 0);
            default -> {
                // 未知 stage：无聚合列可推导
            }
        }
        return f;
    }

    private static void putPayloadValue(Map<String, Object> f, String col,
                                        Map<String, Object> payload, String key) {
        if (payload != null && payload.get(key) != null) {
            f.put(col, String.valueOf(payload.get(key)));
        }
    }

    /**
     * 路径防穿越：fileName 必须是纯文件名（{@code Path.of(fn).getFileName()} 与其一致）；
     * getFileName() 为 null（根路径等）也视为非法（review finding 4：原实现 NPE → 500）。
     */
    private static String safeFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            throw new IllegalArgumentException("file name is required");
        }
        Path p = Path.of(fileName);
        Path namePath = p.getFileName();
        if (namePath == null) {
            throw new IllegalArgumentException("invalid file name: " + fileName);
        }
        String name = namePath.toString();
        if (!name.equals(fileName) || name.equals(".") || name.equals("..")) {
            throw new IllegalArgumentException("invalid file name: " + fileName);
        }
        return name;
    }

    /** 44 字节标准 WAV 头：RIFF/fmt(16)/data，LITTLE_ENDIAN，16k/16bit mono。 */
    private static byte[] wavHeader(int pcmBytes) {
        int dataSize = pcmBytes;
        int byteRate = 16000 * 2; // 16k * 16bit mono
        ByteBuffer b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        b.putInt(36 + dataSize);
        b.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        b.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        b.putInt(16);
        b.putShort((short) 1);
        b.putShort((short) 1);
        b.putInt(16000);
        b.putInt(byteRate);
        b.putShort((short) 2);
        b.putShort((short) 16);
        b.put("data".getBytes(StandardCharsets.US_ASCII));
        b.putInt(dataSize);
        return b.array();
    }

    /** Stop accepting writes and let both writers finish their accepted work. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        listeners.clear();
        writer.shutdown();
        boolean interrupted = Thread.interrupted();
        try {
            // A listener can close its own service. It cannot wait for its own executor.
            while (Thread.currentThread() != writerThread && !writer.isTerminated()) {
                try {
                    writer.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (v2Pipeline != null) v2Pipeline.close();
        } catch (RuntimeException e) {
            LOG.warn("telemetry v2 pipeline close failed: {}", String.valueOf(e.getMessage()));
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
