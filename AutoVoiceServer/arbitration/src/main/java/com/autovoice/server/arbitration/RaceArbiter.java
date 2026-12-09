package com.autovoice.server.arbitration;

import com.autovoice.server.contracts.ArbiterDecision;
import com.autovoice.server.contracts.CloudArbiterEvent;
import com.autovoice.server.contracts.DecisionEntry;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.LlmProvider;
import com.autovoice.server.contracts.OfflineCommandHit;
import com.autovoice.server.contracts.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.SpeakTexts;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * Process-lived cloud arbitration pipeline.
 *
 * <p>Future callbacks and timers only post messages. A serial FIFO handler performs admission and
 * dispatch, so winner selection never runs concurrently and needs no per-turn CAS. The pipeline
 * does not know which turn is current; the gateway output permit remains the downstream authority.
 * Cloud-specific policy is intentionally different from the device policy:</p>
 * <ul>
 *   <li>an eligible offline air-condition command enters the ready queue immediately;</li>
 *   <li>an LLM reply is held while offline recognition is unresolved, then released by an offline
 *       miss or the finite offline grace timer;</li>
 *   <li>a safety timer posts a synthetic fallback candidate to bound server resources.</li>
 * </ul>
 */
public final class RaceArbiter {
    private static final Logger LOGGER = System.getLogger(RaceArbiter.class.getName());
    static final long DEFAULT_OFFLINE_GRACE_MS = 1500;

    private static final String SAFETY_TEXT = "网络开小差了，请稍后再试";
    private static final String ARBITER_CLOUD = "cloud";
    private static final String ROUTE_LLM = "llm";
    private static final String ROUTE_NLU_TRADITIONAL = "nlu-traditional";
    private static final int MESSAGE_QUEUE_CAPACITY = 1024;

    private final long safetyTimeoutMs;
    private final long offlineGraceMs;
    private final ScheduledExecutorService scheduler;
    private final DecisionSink sink;
    private final BiConsumer<String, CloudArbiterEvent> eventSink;

    /** Handler-style serial executor backed by the existing shared scheduler. */
    private final BlockingQueue<Runnable> messages = new ArrayBlockingQueue<>(MESSAGE_QUEUE_CAPACITY);
    private final AtomicBoolean draining = new AtomicBoolean(false);

    public RaceArbiter(long safetyTimeoutMs, ScheduledExecutorService scheduler, DecisionSink sink) {
        this(safetyTimeoutMs, DEFAULT_OFFLINE_GRACE_MS, scheduler, sink, (uid, event) -> {});
    }

    public RaceArbiter(long safetyTimeoutMs, long offlineGraceMs,
                       ScheduledExecutorService scheduler, DecisionSink sink) {
        this(safetyTimeoutMs, offlineGraceMs, scheduler, sink, (uid, event) -> {});
    }

    public RaceArbiter(long safetyTimeoutMs, long offlineGraceMs,
                       ScheduledExecutorService scheduler, DecisionSink sink,
                       BiConsumer<String, CloudArbiterEvent> eventSink) {
        this.safetyTimeoutMs = safetyTimeoutMs;
        this.offlineGraceMs = offlineGraceMs;
        this.scheduler = scheduler;
        this.sink = sink;
        this.eventSink = eventSink;
    }

    public CompletableFuture<ArbiterDecision> decide(CompletableFuture<OfflineCommandHit> offline,
                                                     CompletableFuture<Reply> llm,
                                                     SessionContext ctx, String utteranceId) {
        return decide(offline, llm, ctx, utteranceId, null);
    }

    public CompletableFuture<ArbiterDecision> decide(CompletableFuture<OfflineCommandHit> offline,
                                                     CompletableFuture<Reply> llm,
                                                     SessionContext ctx, String utteranceId,
                                                     String segmentId) {
        Turn turn = new Turn(utteranceId, segmentId, offline, llm);

        turn.safetyFuture = scheduler.schedule(
                () -> post(turn, () -> onSafety(turn)), safetyTimeoutMs, TimeUnit.MILLISECONDS);

        // Registration order is explicit. Already-completed futures therefore enter FIFO in this
        // order; otherwise actual callback submission order decides, exactly like a Handler queue.
        offline.whenComplete((hit, error) -> post(turn, () -> onOffline(turn, hit, error)));
        llm.whenComplete((reply, error) -> post(turn, () -> onLlm(turn, reply, error)));
        return turn.output;
    }

    private void onOffline(Turn turn, OfflineCommandHit hit, Throwable error) {
        turn.offlineResolved = true;
        if (error != null || hit == null || !isPriorityOfflineCommand(hit.intent())) {
            if (!turn.llmFuture.isDone()) {
                onEvent(turn.utteranceId, CloudArbiterEvent.pending(ROUTE_LLM, turn.segmentId));
            }
            if (turn.heldLlm != null) {
                Reply ready = turn.heldLlm;
                turn.heldLlm = null;
                dispatchLlm(turn, ready);
            }
            if (turn.onlineFailed) dispatchOnlineFailure(turn);
            return;
        }
        dispatchOffline(turn, hit);
    }

    private void onLlm(Turn turn, Reply reply, Throwable error) {
        if (error != null || reply == null) {
            turn.onlineFailed = true;
            if (turn.winner != null) return;
            if (turn.offlineResolved) dispatchOnlineFailure(turn);
            else turn.replaceGraceFuture(scheduler.schedule(
                    () -> post(turn, () -> dispatchOnlineFailure(turn)),
                    offlineGraceMs, TimeUnit.MILLISECONDS));
            return;
        }
        onEvent(turn.utteranceId, CloudArbiterEvent.received(ROUTE_LLM));
        if (turn.offlineResolved) {
            dispatchLlm(turn, reply);
            return;
        }
        turn.heldLlm = reply;
        long generation = ++turn.graceGeneration;
        turn.replaceGraceFuture(scheduler.schedule(
                () -> post(turn, () -> onGraceExpired(turn, generation)),
                offlineGraceMs,
                TimeUnit.MILLISECONDS));
    }

    private void onGraceExpired(Turn turn, long generation) {
        if (generation != turn.graceGeneration || turn.heldLlm == null) return;
        Reply ready = turn.heldLlm;
        turn.heldLlm = null;
        dispatchLlm(turn, ready);
    }

    private void dispatchOffline(Turn turn, OfflineCommandHit hit) {
        onEvent(turn.utteranceId, CloudArbiterEvent.received(ROUTE_NLU_TRADITIONAL));
        if (turn.winner != null) {
            if (Winner.LLM == turn.winner) {
                onEvent(turn.utteranceId, CloudArbiterEvent.lost(
                        ROUTE_NLU_TRADITIONAL, CloudArbiterEvent.Reason.LLM_ALREADY_WON));
            }
            return;
        }
        turn.winner = Winner.OFFLINE;
        turn.cancelTimers();
        Reply reply = Reply.ofAction(hit.intent(), SpeakTexts.speak(hit.intent()));
        log(entry(turn.utteranceId, ROUTE_NLU_TRADITIONAL, "offline_won"));
        onEvent(turn.utteranceId, CloudArbiterEvent.won(
                ROUTE_NLU_TRADITIONAL, CloudArbiterEvent.Reason.PRIORITY, "offline_won"));
        if (turn.heldLlm != null) {
            turn.heldLlm = null;
            onEvent(turn.utteranceId, CloudArbiterEvent.lost(
                    ROUTE_LLM, CloudArbiterEvent.Reason.COMMAND_ALREADY_WON));
        }
        turn.output.complete(new ArbiterDecision(reply, "offline_won", hit.text()));
    }

    private void dispatchLlm(Turn turn, Reply reply) {
        if (turn.winner != null) {
            if (Winner.OFFLINE == turn.winner) {
                onEvent(turn.utteranceId, CloudArbiterEvent.lost(
                        ROUTE_LLM, CloudArbiterEvent.Reason.COMMAND_ALREADY_WON));
            }
            return;
        }
        turn.winner = Winner.LLM;
        turn.cancelTimers();
        log(entry(turn.utteranceId, ROUTE_LLM, "llm_reply"));
        onEvent(turn.utteranceId, CloudArbiterEvent.won(
                ROUTE_LLM, CloudArbiterEvent.Reason.PRIORITY, "llm_reply"));
        turn.output.complete(new ArbiterDecision(reply, "llm_reply", null));
    }

    private void onSafety(Turn turn) {
        if (turn.winner != null) return;
        turn.winner = Winner.SAFETY;
        turn.heldLlm = null;
        turn.cancelTimers();
        log(entry(turn.utteranceId, ROUTE_LLM, "safety_timeout"));
        onEvent(turn.utteranceId, CloudArbiterEvent.won(
                ROUTE_LLM, CloudArbiterEvent.Reason.LLM_TIMEOUT, "safety_timeout"));
        turn.output.complete(new ArbiterDecision(
                Reply.ofText(SAFETY_TEXT), "safety_timeout", null));
    }

    /** Terminal failure is not pending work. Preserve only the finite offline rescue window. */
    private void dispatchOnlineFailure(Turn turn) {
        if (!turn.onlineFailed || turn.winner != null) return;
        turn.winner = Winner.FAILURE;
        turn.heldLlm = null;
        turn.cancelTimers();
        log(entry(turn.utteranceId, ROUTE_LLM, "online_failed"));
        onEvent(turn.utteranceId, CloudArbiterEvent.won(
                ROUTE_LLM, CloudArbiterEvent.Reason.LLM_FAILED, "online_failed"));
        turn.output.complete(new ArbiterDecision(Reply.ofText(SAFETY_TEXT), "online_failed", null));
    }

    private void post(Turn turn, Runnable message) {
        if (!messages.offer(message)) {
            turn.output.completeExceptionally(
                    new RejectedExecutionException("arbitration message queue overflow"));
            LOGGER.log(Level.ERROR, "arbitration message queue overflow");
            return;
        }
        if (draining.compareAndSet(false, true)) scheduler.execute(this::drainMessages);
    }

    private void drainMessages() {
        boolean ownsDrain = true;
        try {
            do {
                Runnable message;
                while ((message = messages.poll()) != null) {
                    try {
                        message.run();
                    } catch (RuntimeException failure) {
                        LOGGER.log(Level.ERROR, "arbitration message failed", failure);
                    }
                }
                draining.set(false);
                ownsDrain = false;
                // A producer may enqueue between poll()==null and draining=false.
                if (messages.isEmpty() || !draining.compareAndSet(false, true)) return;
                ownsDrain = true;
            } while (true);
        } finally {
            // A released drain no longer owns this flag: another consumer may already be running.
            if (ownsDrain) {
                draining.set(false);
                if (!messages.isEmpty() && draining.compareAndSet(false, true)) {
                    scheduler.execute(this::drainMessages);
                }
            }
        }
    }

    private void onEvent(String utteranceId, CloudArbiterEvent event) {
        try {
            eventSink.accept(utteranceId, event);
        } catch (RuntimeException failure) {
            LOGGER.log(Level.WARNING, "arbitration event observer failed", failure);
        }
    }

    private void log(DecisionEntry entry) {
        try {
            sink.log(entry);
        } catch (RuntimeException failure) {
            LOGGER.log(Level.WARNING, "arbitration decision observer failed", failure);
        }
    }

    /** Legacy single-route entry uses the same message pipeline. */
    public CompletableFuture<Reply> decide(String text, LlmProvider llm,
                                           SessionContext ctx, String utteranceId) {
        CompletableFuture<OfflineCommandHit> offline = CompletableFuture.completedFuture(null);
        return decide(offline, llm.chat(text, ctx, utteranceId), ctx, utteranceId)
                .thenApply(ArbiterDecision::reply);
    }

    private static boolean isPriorityOfflineCommand(Intent intent) {
        if ("conversation".equals(intent.domain()) && "exit_dialogue".equals(intent.intent())) return true;
        if (!"climate".equals(intent.domain())) return false;
        return "power_on".equals(intent.intent())
                || "power_off".equals(intent.intent())
                || "set_temperature".equals(intent.intent());
    }

    private static DecisionEntry entry(String utteranceId, String route, String reason) {
        return new DecisionEntry(ARBITER_CLOUD, route, reason,
                utteranceId, System.currentTimeMillis());
    }

    private enum Winner { OFFLINE, LLM, SAFETY, FAILURE }

    private static final class Turn {
        final String utteranceId;
        final String segmentId;
        final CompletableFuture<OfflineCommandHit> offlineFuture;
        final CompletableFuture<Reply> llmFuture;
        final CompletableFuture<ArbiterDecision> output = new CompletableFuture<>();
        boolean offlineResolved;
        boolean onlineFailed;
        Reply heldLlm;
        long graceGeneration;
        Winner winner;
        java.util.concurrent.ScheduledFuture<?> safetyFuture;
        java.util.concurrent.ScheduledFuture<?> graceFuture;

        void replaceGraceFuture(java.util.concurrent.ScheduledFuture<?> next) {
            if (graceFuture != null) {
                graceFuture.cancel(false);
            }
            graceFuture = next;
        }

        void cancelTimers() {
            if (safetyFuture != null) {
                safetyFuture.cancel(false);
                safetyFuture = null;
            }
            if (graceFuture != null) {
                graceFuture.cancel(false);
                graceFuture = null;
            }
        }

        Turn(String utteranceId, String segmentId,
             CompletableFuture<OfflineCommandHit> offlineFuture,
             CompletableFuture<Reply> llmFuture) {
            this.utteranceId = utteranceId;
            this.segmentId = segmentId;
            this.offlineFuture = offlineFuture;
            this.llmFuture = llmFuture;
        }
    }
}
