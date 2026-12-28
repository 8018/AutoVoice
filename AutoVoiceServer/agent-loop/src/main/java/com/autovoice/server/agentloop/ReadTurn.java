package com.autovoice.server.agentloop;

import com.autovoice.server.contracts.tools.*;
import java.util.List;
import java.util.Optional;

/**
 * Optional in-process view of one managed read request. Owned by the model worker.
 * Only the dispatch guard may read its frozen batch from a tool worker.
 * Raw results flow into observe, never back out as model guidance.
 */
public interface ReadTurn {
    enum FailureKind { INVALID_ARGUMENT, TRANSIENT, DENIED, UNKNOWN }

    /** Keep the request ABI and its single release callback intact across decorators. */
    record Scoped(ToolExecutor delegate, ReadTurn turn) implements ToolExecutor {
        public String execute(String name, String args) { return delegate.execute(name, args); }
        public String execute(String name, String args, ToolCallTrace trace) {
            return delegate.execute(name, args, trace);
        }
        public String executeCall(String id, String name, String args, ToolCallTrace trace) {
            return delegate.executeCall(id, name, args, trace);
        }
    }

    static Optional<ReadTurn> from(ToolExecutor.ToolProvider.Request request) {
        return request.executor() instanceof Scoped scoped ? Optional.of(scoped.turn()) : Optional.empty();
    }

    record Call(String id, String name, String boundArgs) {}
    record Check(boolean allowed, String reason) {}
    /** A null failure denotes transport success, independent of evidence coverage. */
    record Outcome(Call call, String content, FailureKind failure) {}
    enum Next { CONTINUE, CORRECT, RETRY, FINISH }
    record Decision(Next next, String feedback, String answer) {}

    boolean observeOnly();
    List<FunctionTool> visibleTools();
    String guidance();
    /** Only normalized evidence for this ID may be reflected in a tool message. */
    default String feedback(String id) { return ""; }
    Check check(List<Call> calls);
    Decision observe(List<Outcome> outcomes);
    Decision reviewAnswer();
    /** A grounded fallback if there is no budget to continue. */
    String answer();
}
