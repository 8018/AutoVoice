package com.autovoice.server.agentloop;

import com.autovoice.server.contracts.StageGate;
import java.util.List;
import java.util.Optional;

/** Provider-neutral bounded model/tool loop shared by text and speech backends. */
public final class AgentLoop<M, R> {
    public record Policy(int maxRounds, long toolBudgetMs, boolean disableToolsOnLastRound,
                         long executionBudgetMs) {
        public Policy(int maxRounds, long toolBudgetMs, boolean disableToolsOnLastRound) {
            this(maxRounds, toolBudgetMs, disableToolsOnLastRound,
                    toolBudgetMs == Long.MAX_VALUE ? 45_000 : toolBudgetMs > 0 ? toolBudgetMs : 10_000);
        }
        public Policy {
            if (maxRounds < 1) throw new IllegalArgumentException("maxRounds must be positive");
            if (executionBudgetMs <= 0) throw new IllegalArgumentException("execution budget must be positive");
            toolBudgetMs = Math.max(0, toolBudgetMs);
        }
    }

    public enum Step { PASS, CONTINUE, FINISH }
    public record Review<R>(Step step, R reply) {
        public static <R> Review<R> pass() { return new Review<>(Step.PASS, null); }
        public static <R> Review<R> again() { return new Review<>(Step.CONTINUE, null); }
        public static <R> Review<R> finish(R reply) { return new Review<>(Step.FINISH, java.util.Objects.requireNonNull(reply)); }
    }

    public interface Adapter<M, R> {
        /** CONTINUE requires the adapter to have prepared the next request. */
        default Review<R> preflight(M message, List<AgentToolCall> calls) throws Exception { return Review.pass(); }
        default Review<R> reviewAnswer(M message) throws Exception { return Review.pass(); }

        M callModel(int round, boolean toolsAllowed) throws Exception;

        /** Abort this request's transport only on its own deadline/interruption, never arbitration. */
        default void cancelExecution() { }

        List<AgentToolCall> toolCalls(M message);

        Optional<R> terminal(M message, List<AgentToolCall> calls) throws Exception;

        /** Allows a read-only tool result to become a terminal application reply. */
        default Optional<R> terminalAfterTools(M message, List<AgentToolResult> results) throws Exception {
            return Optional.empty();
        }

        void appendToolResults(M message, List<AgentToolResult> results) throws Exception;

        R finish(M message) throws Exception;

        R exhausted(M lastMessage) throws Exception;
    }

    private final StageGate gate;
    private final Policy policy;
    private final RequestToolExecutor tools;
    private final Adapter<M, R> adapter;
    private final AgentExecutionRuntime runtime;

    public AgentLoop(Policy policy, RequestToolExecutor tools, Adapter<M, R> adapter,
                     AgentExecutionRuntime runtime) {
        this(policy, tools, adapter, runtime, StageGate.OPEN);
    }

    public AgentLoop(Policy policy, RequestToolExecutor tools, Adapter<M, R> adapter,
                     AgentExecutionRuntime runtime, StageGate gate) {
        this.gate = gate;
        this.policy = policy;
        this.tools = tools;
        this.adapter = adapter;
        this.runtime = runtime;
    }

    public R run() throws Exception {
        ExecutionBudget budget = new ExecutionBudget(policy.executionBudgetMs(), runtime);
        return budget.run(() -> runWithinBudget(budget), adapter::cancelExecution);
    }

    private R runWithinBudget(ExecutionBudget budget) throws Exception {
        gate.start(); // budget worker dequeued
        long startedAt = System.nanoTime();
        M last = null;
        for (int round = 1; round <= policy.maxRounds(); round++) {
            budget.check();
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("agent loop cancelled");
            }
            boolean withinBudget = policy.toolBudgetMs() == Long.MAX_VALUE
                    || policy.toolBudgetMs() > 0
                    && System.nanoTime() - startedAt < java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(policy.toolBudgetMs());
            boolean lastRound = round == policy.maxRounds();
            boolean toolsAllowed = withinBudget && !(lastRound && policy.disableToolsOnLastRound());
            gate.start();
            last = adapter.callModel(round, toolsAllowed);
            budget.check();
            List<AgentToolCall> calls = adapter.toolCalls(last);
            if (calls.isEmpty()) {
                var review = adapter.reviewAnswer(last);
                if (review.step() == Step.FINISH) return review.reply();
                if (review.step() == Step.CONTINUE) continue;
                return adapter.finish(last);
            }
            if (!toolsAllowed) {
                throw new IllegalStateException("model called a tool while tools are disabled");
            }
            if (policy.toolBudgetMs() != Long.MAX_VALUE && System.nanoTime() - startedAt >=
                    java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(policy.toolBudgetMs())) {
                throw new java.util.concurrent.TimeoutException("agent tool budget exhausted");
            }
            gate.start(); // terminal tools can bypass the ordinary executor
            var review = adapter.preflight(last, calls);
            if (review.step() == Step.FINISH) return review.reply();
            if (review.step() == Step.CONTINUE) continue;
            Optional<R> terminal = adapter.terminal(last, calls);
            if (terminal.isPresent()) return terminal.get();
            List<AgentToolResult> results = tools.execute(calls, budget, gate);
            budget.check();
            gate.start(); // preparation of a follow-up action is a new stage
            Optional<R> terminalAfterTools = adapter.terminalAfterTools(last, results);
            if (terminalAfterTools.isPresent()) return terminalAfterTools.get();
            adapter.appendToolResults(last, results);
        }
        return adapter.exhausted(last);
    }
}
