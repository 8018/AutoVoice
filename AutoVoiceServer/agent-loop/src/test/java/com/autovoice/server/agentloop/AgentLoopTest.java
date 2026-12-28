package com.autovoice.server.agentloop;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AgentLoopTest {
    private final AgentExecutionRuntime runtime = new AgentExecutionRuntime();

    @AfterEach void closeRuntime() { runtime.close(); }

    @Test
    void runsModelToolResultModelThroughSharedStateMachine() throws Exception {
        AtomicInteger modelCalls = new AtomicInteger();
        List<AgentToolResult> appended = new ArrayList<>();
        RequestToolExecutor tools = new RequestToolExecutor(call -> "42",
                (call, error) -> error.getMessage(),
                com.autovoice.server.agentloop.ToolExecutionPolicy.conservative(), runtime, false);
        AgentLoop<String, String> loop = new AgentLoop<>(
                // Exercise the state machine without making cold worker startup a one-second SLA.
                new AgentLoop.Policy(3, 10_000, true), tools, new AgentLoop.Adapter<>() {
                    @Override public String callModel(int round, boolean toolsAllowed) {
                        modelCalls.incrementAndGet();
                        return round == 1 ? "tool" : "done";
                    }

                    @Override public List<AgentToolCall> toolCalls(String message) {
                        return "tool".equals(message)
                                ? List.of(new AgentToolCall("1", "get_answer", "{}")) : List.of();
                    }

                    @Override public Optional<String> terminal(String message, List<AgentToolCall> calls) {
                        return Optional.empty();
                    }

                    @Override public void appendToolResults(String message, List<AgentToolResult> results) {
                        appended.addAll(results);
                    }

                    @Override public String finish(String message) { return message; }
                    @Override public String exhausted(String lastMessage) { return "exhausted"; }
                }, runtime);

        assertEquals("done", loop.run());
        assertEquals(2, modelCalls.get());
        assertEquals("42", appended.getFirst().content());
    }

    private class Probe implements AgentLoop.Adapter<String, String> {
        int rounds, terminals, dispatches;
        boolean withCall;

        public String callModel(int round, boolean toolsAllowed) { rounds++; return "draft"; }
        public List<AgentToolCall> toolCalls(String message) {
            return withCall ? List.of(new AgentToolCall("1", "query", "{}")) : List.of();
        }
        public AgentLoop.Review<String> preflight(String m, List<AgentToolCall> calls) {
            return AgentLoop.Review.finish("refused");
        }
        public AgentLoop.Review<String> reviewAnswer(String m) {
            return rounds == 1 ? AgentLoop.Review.again() : AgentLoop.Review.finish("verified");
        }
        public Optional<String> terminal(String message, List<AgentToolCall> calls) {
            terminals++;
            return Optional.empty();
        }
        public void appendToolResults(String message, List<AgentToolResult> results) {}
        public String finish(String message) { return message; }
        public String exhausted(String lastMessage) { return "exhausted"; }

        String run(int rounds) throws Exception {
            var tools = new RequestToolExecutor(c -> { dispatches++; return ""; },
                    (c, e) -> "", ToolExecutionPolicy.conservative(), runtime, false);
            return new AgentLoop<>(new AgentLoop.Policy(rounds, 10_000, true), tools, this, runtime).run();
        }
    }

    @Test void preflightRunsBeforeTerminal() throws Exception {
        var probe = new Probe();
        probe.withCall = true;
        assertEquals("refused", probe.run(3));
        assertEquals(0, probe.terminals);
        assertEquals(0, probe.dispatches);
    }

    @Test void directAnswerCanContinueOnce() throws Exception {
        var probe = new Probe();
        assertEquals("verified", probe.run(3));
        assertEquals(2, probe.rounds);
    }

    @Test void lastRoundCannotContinue() throws Exception {
        var probe = new Probe();
        assertEquals("exhausted", probe.run(1));
        assertEquals(1, probe.rounds);
    }

    @Test void disabledToolsCannotReachPreflightOrExecutor() {
        var probe = new Probe();
        probe.withCall = true;
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> probe.run(1));
        assertEquals(0, probe.terminals);
        assertEquals(0, probe.dispatches);
    }
}
