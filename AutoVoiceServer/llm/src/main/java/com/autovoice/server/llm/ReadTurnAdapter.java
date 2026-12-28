package com.autovoice.server.llm;

import com.autovoice.server.agentloop.*;
import com.autovoice.server.agentloop.AgentLoop.Review;
import com.autovoice.server.contracts.ContentSafetyPolicy;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.agentloop.ReadTurn.*;
import com.autovoice.server.contracts.tools.ToolExecutor;
import com.autovoice.server.safety.ContentSafety;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Function;

/** One request. Only the model worker mutates the read view and appends messages. */
final class ReadTurnAdapter {
    private static final long RESERVE_NS = TimeUnit.SECONDS.toNanos(2);
    private final ReadTurn turn;
    private final List<FunctionTool> snapshot;
    private final List<ObjectNode> messages;
    private final ModelToolPolicy policy;
    private final Function<AgentToolCall,String> bind;
    private final StageGate gate;
    private final long start, limit;
    private final Consumer<String> metric;
    private final ContinuationBudget budget = new ContinuationBudget();
    private final Set<String> ids = new HashSet<>();
    private final Map<String,Call> bound = new ConcurrentHashMap<>();
    private final Map<String,FailureKind> errors = new ConcurrentHashMap<>();
    private List<FunctionTool> visible = List.of();
    private String feedback = "";
    private int round;

    ReadTurnAdapter(ReadTurn turn, List<FunctionTool> snapshot, List<ObjectNode> messages,
                    ModelToolPolicy policy, Function<AgentToolCall,String> bind,
                    StageGate gate, long start, long limitMs, Consumer<String> metric) {
        this.turn = turn;
        this.snapshot = snapshot;
        this.messages = messages;
        this.policy = policy;
        this.bind = bind;
        this.gate = gate;
        this.start = start;
        this.limit = TimeUnit.MILLISECONDS.toNanos(limitMs);
        this.metric = metric;
    }

    boolean enforce() { return turn != null && !turn.observeOnly(); }

    ToolExecutionPolicy executionPolicy() {
        var trusted = ToolExecutionPolicy.declared(snapshot);
        if (!enforce()) return trusted;
        return new ToolExecutionPolicy() {
            public boolean isReadOnly(AgentToolCall call) { return trusted.isReadOnly(call); }
            public boolean isParallelRead(AgentToolCall call) { return trusted.isParallelRead(call); }
            // No cache until the read has been verified. The view owns subsequent deduplication.
        };
    }

    private boolean timeLeft() {
        return ContinuationBudget.canContinue(limit - (System.nanoTime() - start), gate.remainingNanos(), RESERVE_NS);
    }

    List<FunctionTool> begin(int round, boolean allowed) {
        this.round = round;
        gate.start();
        if (!allowed || !budget.hasCapacity() || (round > 1 && !timeLeft())) return visible = List.of();
        var names = turn.visibleTools().stream().map(FunctionTool::name).toList();
        var trusted = ToolExecutionPolicy.declared(snapshot);
        visible = snapshot.stream().filter(t -> names.contains(t.name()))
                .filter(t -> trusted.isReadOnly(new AgentToolCall("",t.name(),"{}")))
                .filter(t -> policy.rejection(t.name(), snapshot).isEmpty()).toList();
        return visible;
    }

    boolean mayStartModel() {
        if (!enforce()) return true;
        gate.start();
        if (Thread.currentThread().isInterrupted()) throw new CancellationException();
        if (System.nanoTime() - start < limit && (round == 1 || timeLeft())) return true;
        visible = List.of();
        return false;
    }

    String guidance() { return turn.guidance() + "\n" + feedback; }

    String arguments(AgentToolCall call) {
        if (enforce()) return bound.get(call.id()).boundArgs();
        String args = bind.apply(call);
        if (turn != null) bound.put(call.id(), new Call(call.id(), call.name(), args));
        return args;
    }

    void dispatch(AgentToolCall call) {
        if (!enforce()) return;
        gate.start();
        if (Thread.currentThread().isInterrupted()) throw new CancellationException();
        if ((round > 1 && !timeLeft()) || System.nanoTime() - start >= limit
                || visible.stream().noneMatch(t -> t.name().equals(call.name())) || !budget.dispatch()) {
            throw new ToolExecutor.ToolFailure("not dispatched", null, FailureKind.DENIED);
        }
    }

    void failure(AgentToolCall call, Throwable error) {
        if (turn == null) return;
        errors.put(call.id(), error instanceof ToolExecutor.ToolFailure typed ? FailureKind.valueOf(typed.kind()) : FailureKind.UNKNOWN);
    }

    Review<Reply> preflight(JsonNode message, List<AgentToolCall> calls) {
        if (!enforce()) return Review.pass();
        gate.start();
        if (calls.size() > 2) return finish();
        for (int i = 0; i < calls.size(); i++) {
            var c = calls.get(i);
            var raw = message.path("tool_calls").get(i);
            var function = raw.path("function");
            if (!"function".equals(raw.path("type").textValue()) || !function.isObject()
                    || !function.path("name").isTextual() || !c.name().matches("[A-Za-z0-9_-]{1,128}")
                    || !function.path("arguments").isTextual() || function.path("arguments").asText().isBlank())
                return finish();
            if (!raw.path("id").isTextual() || c.id().isBlank() || !ids.add(c.id())) return finish();
        }
        if (round > 1 && !timeLeft()) return finish();
        var proposed = new ArrayList<Call>();
        for (var c : calls) {
            if (c.cacheKey() == null || visible.stream().noneMatch(t -> t.name().equals(c.name()))
                    || policy.rejection(c.name(), visible).isPresent()
                    || DeepSeekMessageSupport.isTerminalTool(message.path("tool_calls"), policy)) {
                return reject(message,calls,"调用不在当前允许范围内");
            }
            String args;
            try {
                args = bind.apply(c);
            } catch (IllegalArgumentException malformed) {
                rethrowControl(malformed);
                return reject(message,calls,"请更正参数");
            }
            ContentSafety.requireAllowed("bound-arguments",args);
            if (args == null || args.isBlank() || new AgentToolCall(c.id(),c.name(),args).cacheKey() == null)
                return reject(message,calls,"请更正参数");
            proposed.add(new Call(c.id(),c.name(),args));
        }
        var check = turn.check(List.copyOf(proposed));
        if (!check.allowed()) return reject(message,calls,check.reason());
        if (!budget.tryBatch(calls.size())) return finish();
        proposed.forEach(c -> bound.put(c.id(),c));
        return Review.pass();
    }

    private Review<Reply> reject(JsonNode message, List<AgentToolCall> calls, String reason) {
        if (!advance(new Decision(Next.CORRECT,reason,null))) return finish();
        appendCalls(message);
        for (var c : calls) messages.add(DeepSeekMessageSupport.toolResultMessage(c.id(),"未执行：" + feedback));
        return Review.again();
    }

    private boolean advance(Decision decision) {
        gate.start();
        if (decision.next() == Next.FINISH || round >= DeepSeekLlmProvider.MAX_LLM_ROUNDS - 1
                || !budget.hasCapacity() || !timeLeft() || turn.visibleTools().isEmpty()) return false;
        if (decision.next() == Next.CORRECT && !budget.tryCorrection()) return false;
        if (decision.next() == Next.RETRY && !budget.tryRetry()) return false;
        feedback = Objects.toString(decision.feedback(),"");
        ContentSafety.requireAllowed("read-feedback",feedback);
        return true;
    }

    Review<Reply> review(JsonNode message) {
        if (turn == null) return Review.pass();
        if (!enforce()) {
            try {
                metric.accept(Objects.equals(turn.answer(),message.path("content").asText()) ? "same" : "different");
            } catch (RuntimeException ex) {
                rethrowControl(ex);
                metric.accept("unavailable");
            }
            return Review.pass();
        }
        if (visible.isEmpty()) return finish();
        var decision = turn.reviewAnswer();
        if (advance(decision)) return Review.again();
        return Review.finish(answer(decision.answer()));
    }

    Optional<Reply> observe(List<AgentToolResult> results) {
        if (turn == null) return Optional.empty();
        budget.releaseUnused();
        var outcomes = results.stream().map(r -> {
            var c = r.call();
            var call = bound.getOrDefault(c.id(),new Call(c.id(), c.name(), c.argumentsJson()));
            return new Outcome(call, r.error() ? "" : r.content(),
                    r.error() ? errors.getOrDefault(c.id(),FailureKind.UNKNOWN) : null);
        }).toList();
        if (!enforce()) {
            try {
                metric.accept(turn.observe(outcomes).next().name().toLowerCase(Locale.ROOT));
            } catch (RuntimeException ex) {
                rethrowControl(ex);
                metric.accept("unavailable");
            }
            return Optional.empty();
        }
        var decision = turn.observe(outcomes);
        if (advance(decision)) return Optional.empty();
        return Optional.of(answer(decision.answer()));
    }

    private void appendCalls(JsonNode message) {
        var assistant = DeepSeekMessageSupport.assistantToolCallsMessage(message);
        assistant.remove("content");
        messages.add(assistant);
    }

    void append(JsonNode message, List<AgentToolResult> results) {
        appendCalls(message);
        for (var result : results) {
            String id = result.call().id();
            String status = result.error() ? errors.getOrDefault(id, FailureKind.UNKNOWN).name() : "ok";
            String detail = turn.feedback(id);
            ContentSafety.requireAllowed("read-result", detail);
            messages.add(DeepSeekMessageSupport.toolResultMessage(id, status + " " + detail));
        }
    }

    private Review<Reply> finish() { return Review.finish(answer(null)); }

    private Reply answer(String value) {
        gate.start();
        if (value == null || value.isBlank()) value = turn.answer();
        ContentSafety.requireAllowed("read-answer",value);
        return Reply.ofText(value);
    }

    private static void rethrowControl(RuntimeException error) {
        StageGate.Revoked.rethrow(error);
        if (ContentSafetyPolicy.Blocked.causedBy(error)) throw new ContentSafetyPolicy.Blocked();
        var seen = new IdentityHashMap<Throwable,Boolean>();
        for (Throwable t = error; t != null && seen.put(t,true) == null; t = t.getCause()) {
            if (t instanceof CancellationException cancel) throw cancel;
            if (t instanceof InterruptedException || t instanceof TimeoutException) throw new CompletionException(t);
        }
    }
}
