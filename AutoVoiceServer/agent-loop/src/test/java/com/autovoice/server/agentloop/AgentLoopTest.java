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
}
