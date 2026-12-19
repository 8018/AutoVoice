package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetryEnvelopeV2;
import com.autovoice.server.contracts.telemetry.TelemetryEventV2;
import com.autovoice.server.contracts.telemetry.TelemetryFields;
import com.autovoice.server.telemetry.TelemetryV2Models.DomainOperation;
import com.autovoice.server.telemetry.TelemetryV2Models.IngestHealthRow;
import com.autovoice.server.telemetry.TelemetryV2Models.RawEventRow;
import com.autovoice.server.telemetry.TelemetryV2Models.SessionRow;
import com.autovoice.server.telemetry.TelemetryV2Models.TurnFact;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Telemetry 2.0 write engine: one bounded queue, one writer thread, one persistent SQLite
 * writer connection and one transaction per micro-batch. Plain class (no Spring
 * annotations) wired by {@link TelemetryConfig} through {@code TelemetryService#v2Pipeline()}.
 *
 * <p>{@link #submit(TelemetryEnvelopeV2)} validates and sanitizes synchronously (recursive
 * sensitive-key blocking plus L2 transcript blocking when transcript capture is disabled),
 * then only enqueues. The writer gathers up to {@value #MAX_BATCH_EVENTS} events or waits
 * {@value #BATCH_WAIT_MS} ms, inserts raw events ({@code INSERT OR IGNORE} on the unique
 * event_uid), recomputes only the facts of actually inserted events' turns from all raw
 * rows, applies rollup deltas, derives navigation domain operations, upserts sessions and
 * health rows, commits, then calls the optional live publisher.</p>
 */
public final class BatchIngestPipeline implements AutoCloseable {

    public static final int MAX_EVENTS_PER_SUBMIT = 512;
    public static final int QUEUE_CAPACITY = 8192;
    public static final int MAX_BATCH_EVENTS = 100;
    public static final long BATCH_WAIT_MS = 200L;
    public static final long HEALTH_BUCKET_MS = 300_000L;
    /** Hard memory bound for queued raw events (batch envelopes may contain up to 512). */
    public static final int MAX_QUEUED_EVENTS = QUEUE_CAPACITY;

    private static final Logger LOG = LoggerFactory.getLogger(BatchIngestPipeline.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final Set<String> L2_KEY_LOWER = Set.of(
            "text", "transcript", "asrtext", "llmtext", "speaktext", "ttstext");
    private static final Set<String> NON_TURN_STAGES =
            Set.of("navigation_operation", "navigation_handshake");
    private static final int PENDING_AUDIO_LIMIT = 8192;

    private final TelemetryProperties props;
    private final LongSupplier clock;
    private final SqliteTelemetryV2Store store;
    private final ArrayBlockingQueue<WorkItem> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final ReentrantLock stateLock = new ReentrantLock();
    private final Condition idleCondition = stateLock.newCondition();
    private final Thread writerThread;
    private final AtomicBoolean storeClosed = new AtomicBoolean(false);
    /** Only the writer thread touches this map. */
    private final LinkedHashMap<String, String> pendingAudioPaths = new LinkedHashMap<>();

    private long submittedOps;
    private long completedOps;
    /** Queued (not yet picked up) events, guarded by stateLock. */
    private long queuedEvents;
    private volatile boolean closing;
    private volatile TelemetryV2LivePublisher livePublisher;
    private volatile Throwable lastFailure;

    public BatchIngestPipeline(TelemetryProperties props) {
        this(props, System::currentTimeMillis);
    }

    public BatchIngestPipeline(TelemetryProperties props, LongSupplier clock) {
        if (props == null) throw new IllegalArgumentException("props must not be null");
        if (clock == null) throw new IllegalArgumentException("clock must not be null");
        this.props = props;
        this.clock = clock;
        this.store = new SqliteTelemetryV2Store(props.dbPath());
        this.writerThread = new Thread(this::writerLoop, "telemetry-v2-writer");
        this.writerThread.setDaemon(true);
        this.writerThread.start();
    }

    // ---------------------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------------------

    /** The store owned by this pipeline (same persistent writer connection). */
    public SqliteTelemetryV2Store store() {
        return store;
    }

    public String dbPath() {
        return store.dbPath();
    }

    public void setLivePublisher(TelemetryV2LivePublisher publisher) {
        this.livePublisher = publisher;
    }

    /** Last writer failure, if any (diagnostics only). */
    public Throwable lastFailure() {
        return lastFailure;
    }

    /**
     * Validate, normalize and sanitize an envelope, then enqueue it without waiting for
     * the database. At most 512 events are accepted.
     *
     * @return {@code false} when the bounded queue is full or the pipeline is closing
     * @throws IllegalArgumentException for an invalid envelope/event
     */
    public boolean submit(TelemetryEnvelopeV2 envelope) {
        PreparedBatch prepared = prepare(envelope);
        stateLock.lock();
        try {
            int events = prepared.events.size();
            if (closing || !writerThread.isAlive()
                    || queuedEvents + events > MAX_QUEUED_EVENTS
                    || !queue.offer(new BatchWork(prepared))) {
                return false;
            }
            queuedEvents += events;
            submittedOps++;
            return true;
        } finally {
            stateLock.unlock();
        }
    }

    /** Block until every operation enqueued so far has been processed. */
    public void flush() {
        awaitIdle(Long.MAX_VALUE);
    }

    /**
     * Wait until all queued work has been processed by the writer thread.
     *
     * @return true when idle, false on timeout, interruption or writer death
     */
    public boolean awaitIdle(long timeoutMs) {
        boolean indefinite = timeoutMs < 0 || timeoutMs >= Long.MAX_VALUE / 4;
        long deadlineNanos = indefinite ? 0L
                : System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        stateLock.lock();
        try {
            while (completedOps < submittedOps) {
                if (!writerThread.isAlive()) return false;
                if (indefinite) {
                    idleCondition.await();
                } else {
                    long remaining = deadlineNanos - System.nanoTime();
                    if (remaining <= 0L) return false;
                    idleCondition.awaitNanos(remaining);
                }
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            stateLock.unlock();
        }
    }

    /**
     * Queue retention cleanup. Runs on the writer thread so it serializes with batches;
     * deletes raw events, domain operations and health by received/created cutoff, turn
     * facts by updated cutoff, rebuilds rollups from the surviving facts and performs a
     * passive WAL checkpoint.
     */
    public void cleanupOlderThan(long cutoffMs) {
        enqueueControl(new CleanupWork(cutoffMs), "retention cleanup");
    }

    /**
     * Queue an audio path update. If the turn fact exists it is updated immediately
     * (revision/updated_ms incremented and the live publisher notified); otherwise the path
     * is remembered and applied when the turn is first materialized.
     */
    public void setAudioPath(String turnId, String audioPath) {
        if (turnId == null || turnId.isBlank()) return;
        enqueueControl(new AudioPathWork(turnId, audioPath), "setAudioPath " + turnId);
    }

    /** Queue a {@code v2_audio_audit_log} row (serialized through the writer thread). */
    public void auditAudio(String action, String targetDeviceId, String targetTurnId,
                           String actorRole, String remoteAddr) {
        if (action == null || action.isBlank()) return;
        enqueueControl(new AuditWork(action, targetDeviceId, targetTurnId, actorRole, remoteAddr),
                "audit " + action);
    }

    /**
     * Drain all queued work, stop the writer thread and close the store connection.
     * Idempotent; safe when called from any thread (a call on the writer thread only marks
     * the pipeline closing and returns).
     */
    @Override
    public void close() {
        stateLock.lock();
        try {
            closing = true;
        } finally {
            stateLock.unlock();
        }
        if (Thread.currentThread() == writerThread) {
            // The writer loop observes closing and exits (closing the store in its finally).
            return;
        }
        joinWriter(30_000L);
        if (writerThread.isAlive()) {
            writerThread.interrupt();
            joinWriter(5_000L);
        }
        closeStoreOnce();
        stateLock.lock();
        try {
            idleCondition.signalAll();
        } finally {
            stateLock.unlock();
        }
    }

    public boolean isClosing() {
        return closing;
    }

    // ---------------------------------------------------------------------------------
    // Submission preparation (synchronous validation + sanitization)
    // ---------------------------------------------------------------------------------

    private PreparedBatch prepare(TelemetryEnvelopeV2 envelope) {
        if (envelope == null) throw new IllegalArgumentException("envelope is required");
        if (envelope.schemaVersion() == null || envelope.schemaVersion() != 2) {
            throw new IllegalArgumentException("schemaVersion must be 2");
        }
        List<TelemetryEventV2> events = envelope.events();
        if (events == null) events = List.of();
        if (events.size() > MAX_EVENTS_PER_SUBMIT) {
            throw new IllegalArgumentException(
                    "too many events: " + events.size() + " (max " + MAX_EVENTS_PER_SUBMIT + ")");
        }
        boolean transcriptCapture = props.transcriptCaptureEnabled();
        List<TelemetryEventV2> clean = new ArrayList<>(events.size());
        for (int i = 0; i < events.size(); i++) {
            TelemetryEventV2 event = events.get(i);
            if (event == null) throw new IllegalArgumentException("events[" + i + "] is null");
            if (event.eventUid() == null || event.eventUid().isBlank()) {
                throw new IllegalArgumentException("events[" + i + "].eventUid is required");
            }
            if (event.stage() == null || event.stage().isBlank()) {
                throw new IllegalArgumentException("events[" + i + "].stage is required");
            }
            if (event.eventEpochMs() == null) {
                throw new IllegalArgumentException("events[" + i + "].eventEpochMs is required");
            }
            Map<String, Object> sanitized = sanitizePayload(event.payload(), transcriptCapture);
            clean.add(event.withPayload(sanitized));
        }
        long receivedMs = clock.getAsLong();
        return new PreparedBatch(envelope, receivedMs, List.copyOf(clean));
    }

    /**
     * Recursive sensitive-key redaction using {@link TelemetryFields#isSensitiveKey(String)}
     * followed, when capture is disabled, by replacing every L2 transcript key with
     * {@code "[redacted]"} at any nesting level.
     *
     * <p>A sensitive key whose value is a scalar is replaced with {@code "[blocked]"}.
     * Object-valued sensitive containers (for example {@code "credentials": {"apiKey": ...}})
     * are still walked leaf by leaf so their sensitive children become {@code "[blocked]"}
     * while non-sensitive sibling diagnostics survive; an array under a sensitive key is
     * blocked as a whole.</p>
     */
    static Map<String, Object> sanitizePayload(Map<String, Object> payload, boolean transcriptCapture) {
        if (payload == null || payload.isEmpty()) return Map.of();
        return sanitizeMap(payload, transcriptCapture);
    }

    private static Map<String, Object> sanitizeMap(Map<?, ?> map, boolean transcriptCapture) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            copy.put(key, sanitizeValue(key, entry.getValue(), transcriptCapture));
        }
        return copy;
    }

    private static Object sanitizeValue(String key, Object value, boolean transcriptCapture) {
        boolean sensitive = TelemetryFields.isSensitiveKey(key);
        boolean l2Key = L2_KEY_LOWER.contains(key.toLowerCase(Locale.ROOT));
        if (value instanceof Map<?, ?> map) {
            if (l2Key && !transcriptCapture) return "[redacted]";
            // Preserve the object shape and block its sensitive leaves (a sensitive
            // container key such as "credentials" does not hide otherwise-safe siblings).
            return sanitizeMap(map, transcriptCapture);
        }
        if (sensitive) return "[blocked]";
        if (l2Key && !transcriptCapture) return "[redacted]";
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                if (item instanceof Map<?, ?> itemMap) copy.add(sanitizeMap(itemMap, transcriptCapture));
                else copy.add(sanitizeUnkeyed(item, transcriptCapture));
            }
            return copy;
        }
        return value;
    }

    private static Object sanitizeUnkeyed(Object value, boolean transcriptCapture) {
        if (value instanceof Map<?, ?> map) return sanitizeMap(map, transcriptCapture);
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) copy.add(sanitizeUnkeyed(item, transcriptCapture));
            return copy;
        }
        return value;
    }

    // ---------------------------------------------------------------------------------
    // Writer loop
    // ---------------------------------------------------------------------------------

    private void writerLoop() {
        try {
            while (true) {
                WorkItem first;
                try {
                    first = queue.poll(BATCH_WAIT_MS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (first == null) {
                    if (closing && queue.isEmpty()) break;
                    continue;
                }
                if (first instanceof BatchWork batchWork) {
                    releaseQueuedEvents(batchWork.batch.events.size());
                    runBatchCycle(batchWork);
                } else {
                    runControl(first, 1L);
                }
            }
        } catch (Throwable t) {
            LOG.error("telemetry v2 writer loop terminated unexpectedly", t);
            lastFailure = t;
        } finally {
            stateLock.lock();
            try {
                idleCondition.signalAll();
            } finally {
                stateLock.unlock();
            }
            closeStoreOnce();
        }
    }

    /** Gather up to 100 events or wait up to 200 ms, process one transaction, complete ops. */
    private void runBatchCycle(BatchWork first) {
        List<BatchWork> batch = new ArrayList<>();
        List<WorkItem> deferredControls = new ArrayList<>();
        batch.add(first);
        int eventCount = first.batch.events.size();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(BATCH_WAIT_MS);
        while (eventCount < MAX_BATCH_EVENTS) {
            WorkItem next = queue.peek();
            if (next == null) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) break;
                try {
                    next = queue.poll(remaining, TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (next == null) break;
                if (!(next instanceof BatchWork bw)) {
                    deferredControls.add(next);
                    continue;
                }
                batch.add(bw);
                eventCount += bw.batch.events.size();
                releaseQueuedEvents(bw.batch.events.size());
            } else if (next instanceof BatchWork) {
                WorkItem taken = queue.poll();
                if (taken instanceof BatchWork bw) {
                    batch.add(bw);
                    eventCount += bw.batch.events.size();
                    releaseQueuedEvents(bw.batch.events.size());
                }
            } else {
                break; // control item at head: handled in the next writer-loop iteration
            }
        }
        try {
            processBatch(batch);
        } catch (Throwable t) {
            LOG.error("telemetry v2 batch processing failed ({} submissions, {} events)",
                    batch.size(), eventCount, t);
            lastFailure = t;
        }
        completeOps(batch.size());
        for (WorkItem control : deferredControls) {
            runControl(control, 1L);
        }
    }

    private void runControl(WorkItem item, long ops) {
        try {
            if (item instanceof CleanupWork c) {
                store.cleanupOlderThan(c.cutoffMs);
                store.bumpFactsVersion();
            } else if (item instanceof AudioPathWork a) {
                applyAudioPath(a);
            } else if (item instanceof AuditWork a) {
                store.insertAudioAudit(a.action, a.targetDeviceId, a.targetTurnId,
                        a.actorRole, a.remoteAddr, clock.getAsLong());
            }
        } catch (Throwable t) {
            LOG.error("telemetry v2 control operation failed: {}", item.getClass().getSimpleName(), t);
            lastFailure = t;
        } finally {
            completeOps(ops);
        }
    }

    private void completeOps(long ops) {
        stateLock.lock();
        try {
            completedOps += ops;
            idleCondition.signalAll();
        } finally {
            stateLock.unlock();
        }
    }

    private void releaseQueuedEvents(int events) {
        if (events <= 0) return;
        stateLock.lock();
        try {
            queuedEvents = Math.max(0L, queuedEvents - events);
        } finally {
            stateLock.unlock();
        }
    }

    private void enqueueControl(WorkItem item, String description) {
        stateLock.lock();
        try {
            if (closing || !writerThread.isAlive() || !queue.offer(item)) {
                LOG.warn("telemetry v2 dropped control operation {}: pipeline closed or queue full",
                        description);
                return;
            }
            submittedOps++;
        } finally {
            stateLock.unlock();
        }
    }

    // ---------------------------------------------------------------------------------
    // One micro-batch transaction
    // ---------------------------------------------------------------------------------

    private void processBatch(List<BatchWork> batch) throws SQLException {
        long now = clock.getAsLong();
        boolean transactionOpen = false;
        try {
            store.begin();
            transactionOpen = true;

            List<RawEventRow> insertedRows = new ArrayList<>();
            int[] insertedPerSubmission = new int[batch.size()];
            Set<String> candidateTurnIds = new LinkedHashSet<>();
            Set<String> turnsWithInsertedReducibleEvents = new HashSet<>();
            Map<String, SessionAgg> sessions = new LinkedHashMap<>();

            for (int bi = 0; bi < batch.size(); bi++) {
                PreparedBatch prepared = batch.get(bi).batch;
                TelemetryEnvelopeV2 envelope = prepared.envelope;
                for (TelemetryEventV2 event : prepared.events) {
                    RawEventRow row = toRawRow(event, envelope, prepared.receivedMs);
                    long id = store.insertRawEvent(row);
                    if (id == 0L) continue; // duplicate event_uid: idempotent replay
                    insertedPerSubmission[bi]++;
                    RawEventRow inserted = row.withId(id);
                    insertedRows.add(inserted);
                    if (inserted.hasTurnId()) {
                        candidateTurnIds.add(inserted.turnId());
                        if (isReducibleStage(inserted.stage())) {
                            turnsWithInsertedReducibleEvents.add(inserted.turnId());
                        }
                    }
                    if (!inserted.sessionId().isBlank()) {
                        sessions.computeIfAbsent(inserted.sessionId(), SessionAgg::new)
                                .accept(envelope, event, inserted);
                    }
                }
            }

            // Domain operations come only from newly inserted navigation_operation rows.
            for (RawEventRow row : insertedRows) {
                if ("navigation_operation".equals(row.stage())) {
                    DomainOperation operation = deriveDomainOperation(row);
                    if (operation != null) store.insertDomainOperation(operation);
                }
            }

            List<String> updatedTurnIds = new ArrayList<>();
            for (String turnId : candidateTurnIds) {
                // navigation_operation / navigation_handshake never create a turn fact;
                // they only participate when the turn already has reducible events.
                if (!turnsWithInsertedReducibleEvents.contains(turnId)
                        && !store.hasReducibleEvents(turnId)) {
                    continue;
                }
                TurnFact previous = store.findTurnFact(turnId);
                List<RawEventRow> rawRows = store.findRawEventsByTurn(turnId);
                TurnFact reduced;
                try {
                    reduced = TurnFactReducer.reduce(rawRows, now, now);
                } catch (IllegalArgumentException e) {
                    LOG.warn("telemetry v2 skipped unreducible turn {}: {}", turnId, e.getMessage());
                    continue;
                }
                long revision = previous == null ? 1L : previous.revision() + 1L;
                long createdMs = previous == null ? now : previous.createdMs();
                String audioPath = previous == null ? null : previous.audioPath();
                String pendingAudio = pendingAudioPaths.remove(turnId);
                if (pendingAudio != null) audioPath = pendingAudio;
                TurnFact next = reduced.withLifecycle(revision, createdMs, now, audioPath);
                store.saveTurnFact(next);
                store.applyRollupDelta(previous, next);
                updatedTurnIds.add(turnId);
            }

            for (SessionAgg agg : sessions.values()) {
                store.upsertSession(agg.toRow(now));
            }
            if (!updatedTurnIds.isEmpty()) store.bumpFactsVersion();

            for (int bi = 0; bi < batch.size(); bi++) {
                PreparedBatch prepared = batch.get(bi).batch;
                TelemetryEnvelopeV2.ClientHealth health = prepared.envelope.clientHealth();
                if (health == null) continue;
                // A fully duplicated replay must not inflate completeness counters again.
                if (insertedPerSubmission[bi] == 0 && !prepared.events.isEmpty()) continue;
                // Health-only / late-event envelopes carry (0,0): they are not new turns.
                // Turn envelopes use an inclusive range of a positive device sequence.
                long seqDelta = health.seqEnd() <= 0L ? 0L
                        : health.seqEnd() - health.seqStart() + 1L;
                if (seqDelta < 0) seqDelta = 0L;
                store.insertIngestHealth(new IngestHealthRow(
                        prepared.envelope.deviceId(), prepared.envelope.appFlavor(),
                        (prepared.receivedMs / HEALTH_BUCKET_MS) * HEALTH_BUCKET_MS,
                        seqDelta, health.droppedJson(), health.droppedAudio(), prepared.receivedMs));
            }

            store.commit();
            transactionOpen = false;
            publishTurns(updatedTurnIds);
        } catch (SQLException | RuntimeException e) {
            if (transactionOpen) store.rollback();
            throw e;
        }
    }

    private static boolean isReducibleStage(String stage) {
        return stage != null && !NON_TURN_STAGES.contains(stage);
    }

    private RawEventRow toRawRow(TelemetryEventV2 event, TelemetryEnvelopeV2 envelope,
                                 long receivedMs) {
        String payloadJson;
        try {
            payloadJson = MAPPER.writeValueAsString(
                    event.payload() == null ? Map.of() : event.payload());
        } catch (JsonProcessingException e) {
            LOG.warn("telemetry v2 payload serialization failed for event {}: {}",
                    event.eventUid(), e.getMessage());
            payloadJson = "{}";
        }
        return new RawEventRow(0L, event.eventUid(), event.turnId(), event.sessionId(),
                envelope.deviceId(), envelope.deviceModel(), envelope.appFlavor(),
                envelope.appVersion(), envelope.configVersion(), event.spanId(),
                event.parentSpanId(), event.emitter(), event.stage(), event.phase(),
                event.eventEpochMs() == null ? 0L : event.eventEpochMs(), event.deviceMonoMs(),
                event.durationMs(), event.level(), event.result(), event.reason(), event.domain(),
                event.operationId(), payloadJson, receivedMs);
    }

    private DomainOperation deriveDomainOperation(RawEventRow row) {
        Map<String, Object> payload = parsePayload(row.payloadJson());
        String operationUid = firstNonBlank(payload, "operationUid", "operation_uid");
        if (operationUid == null) operationUid = row.eventUid();
        String operationName = firstNonBlank(payload,
                "operationName", "operation", "operation_name");
        if (operationName == null) operationName = row.operationId();
        if (operationName == null || operationName.isBlank()) operationName = "unknown";
        String outcome = firstNonBlank(payload, "result", "outcome");
        if (outcome == null) outcome = row.result();
        if (outcome == null || outcome.isBlank()) outcome = "unknown";
        Long durationMs = firstNumber(payload, "durationMs", "duration_ms");
        if (durationMs == null) durationMs = row.durationMs();
        Long finishedEpochMs = firstNumber(payload, "finishedEpochMs", "finished_epoch_ms");
        if (finishedEpochMs == null) finishedEpochMs = row.eventEpochMs();
        return new DomainOperation(operationUid, row.turnId(), row.deviceId(), row.appFlavor(),
                row.appVersion(), "navigation", operationName, outcome, durationMs,
                finishedEpochMs, row.receivedMs());
    }

    private static Map<String, Object> parsePayload(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            Map<String, Object> parsed = MAPPER.readValue(json, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String firstNonBlank(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object value = map.get(key);
            if (value instanceof String s && !s.isBlank()) return s.trim();
        }
        return null;
    }

    private static Long firstNumber(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object value = map.get(key);
            if (value instanceof Number n) return n.longValue();
            if (value instanceof String s) {
                try {
                    return (long) Double.parseDouble(s.trim());
                } catch (NumberFormatException ignored) {
                    // try the next candidate key
                }
            }
        }
        return null;
    }

    // ---------------------------------------------------------------------------------
    // Audio path / publish helpers
    // ---------------------------------------------------------------------------------

    private void applyAudioPath(AudioPathWork work) throws SQLException {
        TurnFact existing = store.findTurnFact(work.turnId);
        if (existing == null) {
            if (work.audioPath == null || work.audioPath.isBlank()) {
                pendingAudioPaths.remove(work.turnId);
            } else {
                pendingAudioPaths.put(work.turnId, work.audioPath);
                while (pendingAudioPaths.size() > PENDING_AUDIO_LIMIT) {
                    String eldest = pendingAudioPaths.keySet().iterator().next();
                    pendingAudioPaths.remove(eldest);
                }
            }
            return;
        }
        boolean transactionOpen = false;
        try {
            store.begin();
            transactionOpen = true;
            boolean updated = store.updateTurnAudioPath(work.turnId, work.audioPath, clock.getAsLong());
            store.commit();
            transactionOpen = false;
            if (updated) publishTurns(List.of(work.turnId));
        } catch (SQLException e) {
            if (transactionOpen) store.rollback();
            throw e;
        }
    }

    private void publishTurns(List<String> turnIds) {
        if (turnIds == null || turnIds.isEmpty()) return;
        TelemetryV2LivePublisher publisher = this.livePublisher;
        if (publisher == null) return;
        try {
            publisher.publishTurnIds(List.copyOf(turnIds));
        } catch (RuntimeException e) {
            LOG.warn("telemetry v2 live publisher failed for {} turns", turnIds.size(), e);
        }
    }

    private void joinWriter(long timeoutMs) {
        try {
            writerThread.join(timeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void closeStoreOnce() {
        if (!storeClosed.compareAndSet(false, true)) return;
        try {
            store.close();
        } catch (SQLException e) {
            LOG.warn("telemetry v2 store close failed", e);
        }
    }

    /** Per-session accumulator for one batch; only touched by the writer thread. */
    private static final class SessionAgg {
        final String sessionId;
        String deviceId = "";
        String deviceModel = "";
        String appFlavor = "unknown";
        String appVersion = "";
        String configVersion = "";
        String networkType = "unknown";
        long reconnectCount;
        Long clockOffsetMs;
        Long rttMs;

        SessionAgg(String sessionId) {
            this.sessionId = sessionId;
        }

        void accept(TelemetryEnvelopeV2 envelope, TelemetryEventV2 event, RawEventRow row) {
            if (envelope.deviceId() != null && !envelope.deviceId().isBlank()) deviceId = envelope.deviceId();
            if (envelope.deviceModel() != null && !envelope.deviceModel().isBlank()) {
                deviceModel = envelope.deviceModel();
            }
            if (envelope.appFlavor() != null && !"unknown".equals(envelope.appFlavor())) {
                appFlavor = envelope.appFlavor();
            }
            if (envelope.appVersion() != null && !envelope.appVersion().isBlank()) {
                appVersion = envelope.appVersion();
            }
            if (envelope.configVersion() != null && !envelope.configVersion().isBlank()) {
                configVersion = envelope.configVersion();
            }
            if (envelope.networkType() != null && !envelope.networkType().isBlank()) {
                networkType = envelope.networkType();
            }
            if ("ws_reconnect_ok".equals(event.stage())) reconnectCount++;
            Long offset = numberFromPayload(event.payload(), "clockOffsetMs", "clock_offset_ms");
            if (offset != null) clockOffsetMs = offset;
            Long rtt = numberFromPayload(event.payload(), "rttMs", "rtt_ms");
            if (rtt != null) rttMs = rtt;
        }

        SessionRow toRow(long now) {
            return new SessionRow(sessionId, deviceId, deviceModel, appFlavor, appVersion,
                    configVersion, networkType, now, now, reconnectCount, clockOffsetMs, rttMs);
        }

        private static Long numberFromPayload(Map<String, Object> payload, String... keys) {
            if (payload == null) return null;
            return firstNumber(payload, keys);
        }
    }

    // ---------------------------------------------------------------------------------
    // Queue work items
    // ---------------------------------------------------------------------------------

    private sealed interface WorkItem permits BatchWork, CleanupWork, AudioPathWork, AuditWork {
    }

    private record BatchWork(PreparedBatch batch) implements WorkItem {
    }

    private record CleanupWork(long cutoffMs) implements WorkItem {
    }

    private record AudioPathWork(String turnId, String audioPath) implements WorkItem {
    }

    private record AuditWork(String action, String targetDeviceId, String targetTurnId,
                             String actorRole, String remoteAddr) implements WorkItem {
    }

    private record PreparedBatch(TelemetryEnvelopeV2 envelope, long receivedMs,
                                 List<TelemetryEventV2> events) {
    }
}
