package com.autovoice.server.agentloop;

import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.ContentSafetyPolicy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

/**
 * Per-request tool runner. Declared cacheable successful reads are reused across rounds. Independent reads run
 * concurrently; a possibly mutating call is a dependency barrier. Result order always matches the
 * assistant's tool-call order.
 */
public final class RequestToolExecutor {
    @FunctionalInterface
    public interface Invoker {
        String invoke(AgentToolCall call) throws Exception;
    }

    @FunctionalInterface
    public interface ErrorFormatter {
        String format(AgentToolCall call, Throwable error);
    }

    private final Invoker invoker;
    private final ErrorFormatter errors;
    private final ToolExecutionPolicy policy;
    private final boolean enforceReadOnly;
    private final AgentExecutionRuntime runtime;
    private final java.util.concurrent.ThreadPoolExecutor reads;
    private final ConcurrentMap<String, CompletableFuture<AgentToolResult>> cache =
            new ConcurrentHashMap<>();

    public RequestToolExecutor(Invoker invoker, ErrorFormatter errors,
                               AgentExecutionRuntime runtime) {
        this(invoker, errors, ToolExecutionPolicy.conservative(), runtime);
    }

    public RequestToolExecutor(Invoker invoker, ErrorFormatter errors, ToolExecutionPolicy policy,
                               AgentExecutionRuntime runtime) {
        this(invoker, errors, policy, runtime, true);
    }

    /**
     * D04 只读准入:默认路径({@code enforceReadOnly=true})只执行策略批准的只读工具,
     * 写入/未声明工具拒绝执行并给出结构化原因;仅在明确关停的调用方(如调度语义测试)
     * 才允许写工具执行。
     */
    public RequestToolExecutor(Invoker invoker, ErrorFormatter errors, ToolExecutionPolicy policy,
                               AgentExecutionRuntime runtime, boolean enforceReadOnly) {
        this.invoker = invoker;
        this.errors = errors;
        this.policy = policy;
        this.enforceReadOnly = enforceReadOnly;
        this.runtime = java.util.Objects.requireNonNull(runtime, "runtime");
        this.reads = runtime.toolReads();
    }

    public List<AgentToolResult> execute(List<AgentToolCall> calls) {
        return execute(calls, null);
    }

    public List<AgentToolResult> execute(List<AgentToolCall> calls, ExecutionBudget budget) {
        return execute(calls, budget, StageGate.OPEN);
    }

    List<AgentToolResult> execute(List<AgentToolCall> calls, ExecutionBudget budget, StageGate gate) {
        List<AgentToolResult> results = new ArrayList<>(calls.size());
        List<AgentToolCall> reads = new ArrayList<>();
        for (AgentToolCall call : calls) {
            if (enforceReadOnly && !policy.isReadOnly(call) && !policy.isApprovedOperation(call)) {
                flush(reads, results, budget, gate);
                results.add(rejected(call));
                continue;
            }
            if (policy.isParallelRead(call)) {
                reads.add(call);
            } else {
                flush(reads, results, budget, gate);
                // An operation may change data read earlier, even if its response later fails.
                if (!policy.isReadOnly(call)) cache.clear();
                results.add(runAndCache(call, cacheKey(call), budget, gate));
            }
        }
        flush(reads, results, budget, gate);
        return results;
    }

    private AgentToolResult rejected(AgentToolCall call) {
        return new AgentToolResult(call,
                "tool \"" + call.name() + "\" rejected: not an approved read-only tool",
                false, true);
    }

    private void flush(List<AgentToolCall> calls, List<AgentToolResult> target, ExecutionBudget budget, StageGate gate) {
        if (calls.isEmpty()) return;
        if (calls.size() == 1) {
            AgentToolCall call = calls.getFirst();
            target.add(runAndCache(call, cacheKey(call), budget, gate));
            calls.clear();
            return;
        }
        // Keep each producer for the entire batch, even if failure evicts it from the request cache
        // before a duplicate would have reached the worker queue.
        var batch = new HashMap<String, CompletableFuture<AgentToolResult>>();
        List<Future<AgentToolResult>> futures = new ArrayList<>();
        try {
            for (AgentToolCall call : calls) {
                String key = cacheKey(call);
                var producer = key == null ? null : batch.get(key);
                if (producer != null) {
                    futures.add(producer.thenApply(result -> cachedFor(call, result)));
                } else {
                    var future = runtime.submitToolRead(() -> runAndCache(call, key, budget, gate));
                    if (key != null) batch.put(key, future);
                    futures.add(future);
                }
            }
            for (int i = 0; i < futures.size(); i++) {
                try {
                    target.add(budget == null ? futures.get(i).get() : budget.await(futures.get(i)));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    target.add(failure(calls.get(i), e));
                } catch (ExecutionException e) {
                    target.add(failure(calls.get(i), e.getCause()));
                } catch (java.util.concurrent.TimeoutException e) {
                    futures.forEach(future -> future.cancel(true));
                    throw new IllegalStateException("agent tool wait budget exhausted", e);
                }
            }
        } finally {
            futures.forEach(future -> future.cancel(true));
            reads.purge();
            calls.clear();
        }
    }

    private String cacheKey(AgentToolCall call) {
        return policy.cacheSuccess(call) ? call.cacheKey() : null;
    }

    private static AgentToolResult cachedFor(AgentToolCall call, AgentToolResult result) {
        return new AgentToolResult(call, result.content(), true, result.error());
    }

    private AgentToolResult runAndCache(AgentToolCall call, String key, ExecutionBudget budget, StageGate gate) {
        try {
            if (budget != null) budget.check();
            else if (Thread.currentThread().isInterrupted()) throw new InterruptedException("tool interrupted");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return failure(call, error);
        } catch (java.util.concurrent.TimeoutException error) {
            return failure(call, error);
        }
        CompletableFuture<AgentToolResult> mine = new CompletableFuture<>();
        CompletableFuture<AgentToolResult> existing = key == null ? null : cache.putIfAbsent(key, mine);
        if (existing != null) {
            try {
                AgentToolResult cached = budget == null ? existing.get() : budget.await(existing);
                return cachedFor(call, cached);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return failure(call, e);
            } catch (ExecutionException e) {
                return failure(call, e.getCause());
            } catch (java.util.concurrent.TimeoutException e) {
                return failure(call, e);
            }
        }
        AgentToolResult result;
        try {
            if (budget != null) budget.check();
            gate.start(); // producer only, after dequeue and cache election
            result = new AgentToolResult(call, invoker.invoke(call), false, false);
            if (budget != null) budget.check();
        } catch (Throwable error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            try {
                result = failure(call, error);
            } catch (RuntimeException terminal) {
                // Complete shared reads exceptionally so duplicate callers cannot wait forever.
                if (key != null) cache.remove(key, mine);
                mine.completeExceptionally(terminal);
                throw terminal;
            }
        }
        if (result.error() && key != null) cache.remove(key, mine);
        mine.complete(result);
        return result;
    }

    private AgentToolResult failure(AgentToolCall call, Throwable error) {
        StageGate.Revoked.rethrow(error);
        var seen = new java.util.IdentityHashMap<Throwable, Boolean>();
        for (Throwable cause = error; cause != null && seen.put(cause, true) == null; cause = cause.getCause()) {
            if (cause instanceof ContentSafetyPolicy.Blocked blocked) throw blocked;
            if (cause instanceof java.util.concurrent.CancellationException cancel) throw cancel;
            if (cause instanceof InterruptedException || cause instanceof java.util.concurrent.TimeoutException) {
                throw new java.util.concurrent.CompletionException(cause);
            }
        }
        return new AgentToolResult(call, errors.format(call, error), false, true);
    }
}
