package com.autovoice.server.arbitration;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.contracts.NluHit;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.businesscatalog.SpeakTexts;
import com.autovoice.server.businesscatalog.SemanticPolicy;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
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
 *   <li>an eligible nlu air-condition command enters the ready queue immediately;</li>
 *   <li>an LLM reply is held while nlu recognition is unresolved, then released by an nlu
 *       miss or the finite nlu grace timer;</li>
 *   <li>a safety timer posts a synthetic fallback candidate to bound server resources.</li>
 * </ul>
 */
public final class RaceArbiter {
    private static final Logger LOGGER = System.getLogger(RaceArbiter.class.getName());
    static final long DEFAULT_NLU_GRACE_MS = 450;

    private static final String SAFETY_TEXT = "网络开小差了，请稍后再试";
    private static final String ARBITER_CLOUD = "cloud";
    private static final String ROUTE_LLM = "llm";
    private static final String ROUTE_NLU_TRADITIONAL = "nlu-traditional";
    static final int MESSAGE_QUEUE_CAPACITY = 1024;

    private final long safetyTimeoutMs;
    private final long nluGraceMs;
    private final ArbiterScheduler scheduler;
    private final DecisionSink sink;
    private final BiConsumer<String, CloudArbiterEvent> eventSink;

    /** Handler-style serial executor backed by the existing shared scheduler. */
    private final BlockingQueue<Runnable> messages = new ArrayBlockingQueue<>(MESSAGE_QUEUE_CAPACITY);
    private final AtomicBoolean draining = new AtomicBoolean(false);

    public RaceArbiter(long safetyTimeoutMs, ScheduledExecutorService scheduler, DecisionSink sink) {
        this(safetyTimeoutMs, DEFAULT_NLU_GRACE_MS, new ExecutorArbiterScheduler(scheduler), sink,
                (uid, event) -> {});
    }

    public RaceArbiter(long safetyTimeoutMs, long nluGraceMs,
                       ScheduledExecutorService scheduler, DecisionSink sink) {
        this(safetyTimeoutMs, nluGraceMs, new ExecutorArbiterScheduler(scheduler), sink, (uid, event) -> {});
    }

    public RaceArbiter(long safetyTimeoutMs, long nluGraceMs,
                       ScheduledExecutorService scheduler, DecisionSink sink,
                       BiConsumer<String, CloudArbiterEvent> eventSink) {
        this(safetyTimeoutMs, nluGraceMs, new ExecutorArbiterScheduler(scheduler), sink, eventSink);
    }

    public RaceArbiter(long safetyTimeoutMs, ArbiterScheduler scheduler, DecisionSink sink) {
        this(safetyTimeoutMs, DEFAULT_NLU_GRACE_MS, scheduler, sink, (uid, event) -> {});
    }

    public RaceArbiter(long safetyTimeoutMs, long nluGraceMs,
                       ArbiterScheduler scheduler, DecisionSink sink) {
        this(safetyTimeoutMs, nluGraceMs, scheduler, sink, (uid, event) -> {});
    }

    public RaceArbiter(long safetyTimeoutMs, long nluGraceMs,
                       ArbiterScheduler scheduler, DecisionSink sink,
                       BiConsumer<String, CloudArbiterEvent> eventSink) {
        this.safetyTimeoutMs = safetyTimeoutMs;
        this.nluGraceMs = nluGraceMs;
        this.scheduler = scheduler;
        this.sink = sink;
        this.eventSink = eventSink;
    }

    public CompletableFuture<ArbiterDecision> decide(CompletableFuture<NluHit> nlu,
                                                     CompletableFuture<Reply> llm,
                                                     SessionContext ctx, String utteranceId) {
        return decide(nlu, llm, ctx, utteranceId, null);
    }

    public CompletableFuture<ArbiterDecision> decide(CompletableFuture<NluHit> nlu,
                                                     CompletableFuture<Reply> llm,
                                                     SessionContext ctx, String utteranceId,
                                                     String segmentId) {
        Turn turn = new Turn(utteranceId, segmentId, nlu, llm);

        turn.safetyFuture = scheduler.schedule(
                safetyTimeoutMs, () -> post(turn, () -> onSafety(turn)));

        // Registration order is explicit. Already-completed futures therefore enter FIFO in this
        // order; otherwise actual callback submission order decides, exactly like a Handler queue.
        nlu.whenComplete((hit, error) -> post(turn, () -> onNlu(turn, hit, error)));
        llm.whenComplete((reply, error) -> post(turn, () -> onLlm(turn, reply, error)));
        return turn.output;
    }

    private void onNlu(Turn turn, NluHit hit, Throwable error) {
        turn.nluResolved = true;
        if (error != null || hit == null || !SemanticPolicy.accepts(hit.candidate())
                || (hit.candidate() != null
                && !hit.candidate().turnId().equals(turn.utteranceId)) || !isPriorityNluCommand(hit.intent())) {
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
        dispatchNlu(turn, hit);
    }

    private void onLlm(Turn turn, Reply reply, Throwable error) {
        if (error != null || reply == null || !SemanticPolicy.accepts(reply.candidate())
                || (reply.candidate() != null
                && !reply.candidate().turnId().equals(turn.utteranceId))) {
            turn.onlineFailed = true;
            if (turn.winner != null) return;
            if (turn.nluResolved) dispatchOnlineFailure(turn);
            else turn.replaceGraceFuture(scheduler.schedule(
                    nluGraceMs, () -> post(turn, () -> dispatchOnlineFailure(turn))));
            return;
        }
        onEvent(turn.utteranceId, CloudArbiterEvent.received(ROUTE_LLM));
        if (turn.nluResolved) {
            dispatchLlm(turn, reply);
            return;
        }
        turn.heldLlm = reply;
        long generation = ++turn.graceGeneration;
        turn.replaceGraceFuture(scheduler.schedule(
                nluGraceMs,
                () -> post(turn, () -> onGraceExpired(turn, generation))));
    }

    private void onGraceExpired(Turn turn, long generation) {
        if (generation != turn.graceGeneration || turn.heldLlm == null) return;
        Reply ready = turn.heldLlm;
        turn.heldLlm = null;
        dispatchLlm(turn, ready);
    }

    private void dispatchNlu(Turn turn, NluHit hit) {
        onEvent(turn.utteranceId, CloudArbiterEvent.received(ROUTE_NLU_TRADITIONAL));
        if (turn.winner != null) {
            if (Winner.LLM == turn.winner) {
                onEvent(turn.utteranceId, CloudArbiterEvent.lost(
                        ROUTE_NLU_TRADITIONAL, CloudArbiterEvent.Reason.LLM_ALREADY_WON));
            }
            return;
        }
        if (turn.output.isDone()) return;
        turn.winner = Winner.NLU;
        turn.cancelTimers();
        String speech = "apply".equals(hit.intent().intent()) ? "收到空调指令" : SpeakTexts.speak(hit.intent());
        Reply reply = hit.candidate() == null ? Reply.ofAction(hit.intent(), speech)
                : Reply.fromCandidate(hit.candidate(), turn.utteranceId, speech);
        log(entry(turn.utteranceId, ROUTE_NLU_TRADITIONAL, "nlu_won"));
        onEvent(turn.utteranceId, CloudArbiterEvent.won(
                ROUTE_NLU_TRADITIONAL, CloudArbiterEvent.Reason.PRIORITY, "nlu_won"));
        if (turn.heldLlm != null) {
            turn.heldLlm = null;
            onEvent(turn.utteranceId, CloudArbiterEvent.lost(
                    ROUTE_LLM, CloudArbiterEvent.Reason.COMMAND_ALREADY_WON));
        }
        turn.output.complete(new ArbiterDecision(reply, "nlu_won", hit.text()));
    }

    private void dispatchLlm(Turn turn, Reply reply) {
        if (turn.winner != null) {
            if (Winner.NLU == turn.winner) {
                onEvent(turn.utteranceId, CloudArbiterEvent.lost(
                        ROUTE_LLM, CloudArbiterEvent.Reason.COMMAND_ALREADY_WON));
            }
            return;
        }
        if (turn.output.isDone()) return;
        turn.winner = Winner.LLM;
        turn.cancelTimers();
        log(entry(turn.utteranceId, ROUTE_LLM, "llm_reply"));
        onEvent(turn.utteranceId, CloudArbiterEvent.won(
                ROUTE_LLM, CloudArbiterEvent.Reason.PRIORITY, "llm_reply"));
        turn.output.complete(new ArbiterDecision(reply, "llm_reply", null));
    }

    private void onSafety(Turn turn) {
        // output.isDone() also covers a turn failed by message-queue overflow: it is terminal and
        // must not publish a late safety winner or decision-log entry.
        if (turn.winner != null || turn.output.isDone()) return;
        turn.winner = Winner.SAFETY;
        turn.heldLlm = null;
        turn.cancelTimers();
        log(entry(turn.utteranceId, ROUTE_LLM, "safety_timeout"));
        onEvent(turn.utteranceId, CloudArbiterEvent.won(
                ROUTE_LLM, CloudArbiterEvent.Reason.LLM_TIMEOUT, "safety_timeout"));
        turn.output.complete(new ArbiterDecision(
                Reply.ofText(SAFETY_TEXT), "safety_timeout", null));
    }

    /** Terminal failure is not pending work. Preserve only the finite nlu rescue window. */
    private void dispatchOnlineFailure(Turn turn) {
        if (!turn.onlineFailed || turn.winner != null || turn.output.isDone()) return;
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
        CompletableFuture<NluHit> nlu = CompletableFuture.completedFuture(null);
        return decide(nlu, llm.chat(text, ctx, utteranceId), ctx, utteranceId)
                .thenApply(ArbiterDecision::reply);
    }

    private static boolean hasEmptySlots(Intent intent) {
        return intent.slots() != null && intent.slots().isEmpty();
    }

    private static boolean isPriorityNluCommand(Intent intent) {
        // BEGIN generated operations
        if ("conversation".equals(intent.domain()) && "exit_dialogue".equals(intent.intent())) return true;
        if ("navigation".equals(intent.domain()) && "stop_navigation".equals(intent.intent())) return hasEmptySlots(intent);
        if (!"climate".equals(intent.domain())) return false;
        return "apply".equals(intent.intent()) || "power_on".equals(intent.intent()) || "power_off".equals(intent.intent()) || "set_temperature".equals(intent.intent());
        // END generated operations
    }

    private DecisionEntry entry(String utteranceId, String route, String reason) {
        return new DecisionEntry(ARBITER_CLOUD, route, reason,
                utteranceId, scheduler.nowMs());
    }

    private enum Winner { NLU, LLM, SAFETY, FAILURE }

    private static final class Turn {
        final String utteranceId;
        final String segmentId;
        final CompletableFuture<NluHit> nluFuture;
        final CompletableFuture<Reply> llmFuture;
        final CompletableFuture<ArbiterDecision> output = new CompletableFuture<>();
        boolean nluResolved;
        boolean onlineFailed;
        Reply heldLlm;
        long graceGeneration;
        Winner winner;
        ArbiterScheduler.ScheduledHandle safetyFuture;
        ArbiterScheduler.ScheduledHandle graceFuture;

        void replaceGraceFuture(ArbiterScheduler.ScheduledHandle next) {
            if (graceFuture != null) {
                graceFuture.cancel();
            }
            graceFuture = next;
        }

        void cancelTimers() {
            if (safetyFuture != null) {
                safetyFuture.cancel();
                safetyFuture = null;
            }
            if (graceFuture != null) {
                graceFuture.cancel();
                graceFuture = null;
            }
        }

        Turn(String utteranceId, String segmentId,
             CompletableFuture<NluHit> nluFuture,
             CompletableFuture<Reply> llmFuture) {
            this.utteranceId = utteranceId;
            this.segmentId = segmentId;
            this.nluFuture = nluFuture;
            this.llmFuture = llmFuture;
        }
    }
}
