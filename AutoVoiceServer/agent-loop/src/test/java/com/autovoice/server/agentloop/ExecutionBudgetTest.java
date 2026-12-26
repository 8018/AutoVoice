package com.autovoice.server.agentloop;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class ExecutionBudgetTest {
    private final AgentExecutionRuntime runtime = new AgentExecutionRuntime();

    @AfterEach void closeRuntime() { runtime.close(); }

    private abstract static class Adapter implements AgentLoop.Adapter<String, String> {
        public List<AgentToolCall> toolCalls(String message) {
            return List.of(new AgentToolCall("1", "get_place", "{}"));
        }
        public Optional<String> terminal(String message, List<AgentToolCall> calls) { return Optional.empty(); }
        public void appendToolResults(String message, List<AgentToolResult> results) { }
        public String finish(String message) { return message; }
        public String exhausted(String message) { return "exhausted"; }
    }

    private RequestToolExecutor tools(AtomicInteger count) {
        return new RequestToolExecutor(call -> { count.incrementAndGet(); return "ok"; },
                (call, error) -> error.toString(),
                com.autovoice.server.agentloop.ToolExecutionPolicy.conservative(), runtime, false);
    }

    @Test
    void revokedWhileBudgetWorkerIsQueuedNeverEntersAdapter() throws Exception {
        var pool = runtime.budgets();
        var release = new CompletableFuture<Void>().orTimeout(10,TimeUnit.SECONDS);
        var valid = new java.util.concurrent.atomic.AtomicBoolean(true);
        var calls = new AtomicInteger();
        var loop = new AgentLoop<>(new AgentLoop.Policy(3, 5000, true), tools(calls), new Adapter() {
            public String callModel(int round, boolean allowed) {
                calls.incrementAndGet();
                return "late";
            }
        }, runtime, valid::get);
        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < pool.getCorePoolSize(); i++) pool.submit(release::join);
            var result = worker.submit(loop::run);
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (pool.getQueue().isEmpty() && System.nanoTime() < end) Thread.sleep(1);
            assertEquals(1,pool.getQueue().size());
            valid.set(false);
            release.complete(null);
            var error = assertThrows(ExecutionException.class, () -> result.get(2,TimeUnit.SECONDS));
            assertInstanceOf(com.autovoice.server.contracts.StageGate.Revoked.class,error.getCause());
            assertEquals(0,calls.get());
        } finally {
            release.complete(null);
        }
    }

    @Test
    void lateModelCannotExecuteTerminalActionEvenIfItIgnoresInterrupt() throws Exception {
        CountDownLatch release = new CountDownLatch(1), stopped = new CountDownLatch(1);
        AtomicInteger terminals = new AtomicInteger(), cancels = new AtomicInteger(), calls = new AtomicInteger();
        var loop = new AgentLoop<>(new AgentLoop.Policy(3, 200, true), tools(calls), new Adapter() {
            public String callModel(int round, boolean allowed) {
                while (release.getCount() != 0) {
                    try { release.await(); } catch (InterruptedException ignored) { }
                }
                stopped.countDown();
                return "late";
            }
            public Optional<String> terminal(String message, List<AgentToolCall> tools) {
                terminals.incrementAndGet(); return Optional.of("navigate");
            }
            public void cancelExecution() { cancels.incrementAndGet(); }
        }, runtime);
        try {
            assertThrows(TimeoutException.class, loop::run);
            assertEquals(1, cancels.get());
        } finally { release.countDown(); }
        assertTrue(stopped.await(2, TimeUnit.SECONDS));
        assertEquals(0, terminals.get());
        assertEquals(0, calls.get());
    }

    @Test
    void timeoutBeforeSerialToolEntrySkipsBothOperations() {
        verifySerialTimeout(true);
    }

    @Test
    void serialToolTimeoutDoesNotStartNextOperation() {
        verifySerialTimeout(false);
    }

    private void verifySerialTimeout(boolean expireBeforeEntry) {
        // Initialize Jackson before AgentLoop starts the 300 ms budget.
        var calls = List.of(new AgentToolCall("1", "get_place", "{}"),
                new AgentToolCall("2", "set_destination", "{}"));
        var parsing = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var releaseParsing = new CompletableFuture<Void>();
        var releaseTool = new CountDownLatch(1);
        var secondEntries = new AtomicInteger();
        var writes = new AtomicInteger();
        RequestToolExecutor executor = new RequestToolExecutor(call -> {
            if (call.name().equals("get_place")) {
                entered.countDown();
                try {
                    releaseTool.await();
                } catch (InterruptedException error) {
                    interrupted.countDown();
                    throw error;
                }
            } else {
                secondEntries.incrementAndGet();
                if (call.name().equals("set_destination")) writes.incrementAndGet();
            }
            return "ok";
        }, (call, error) -> error.toString(), ToolExecutionPolicy.conservative(), runtime, false);
        var loop = new AgentLoop<>(new AgentLoop.Policy(3, 300, true), executor, new Adapter() {
            public String callModel(int round, boolean allowed) { return "tools"; }
            public List<AgentToolCall> toolCalls(String message) {
                parsing.countDown();
                // Ignore cancellation until the caller observes the timeout.
                if (expireBeforeEntry) releaseParsing.join();
                return calls;
            }
        }, runtime);
        var pool = runtime.budgets();
        String phase = expireBeforeEntry ? "before-entry" : "after-entry";
        assertAll(phase,
                () -> {
                    try {
                        assertThrows(TimeoutException.class, loop::run);
                        assertEquals(0, parsing.getCount(), "toolCalls reached");
                        if (!expireBeforeEntry) {
                            assertEquals(0, entered.getCount(), "get_place entered before timeout");
                            assertTrue(interrupted.await(2, TimeUnit.SECONDS), "get_place interrupted");
                        }
                    } finally {
                        releaseParsing.complete(null);
                        releaseTool.countDown();
                        // Do not let runtime.close() supply the interrupt under test.
                        pool.shutdown();
                    }
                },
                () -> assertTrue(pool.awaitTermination(2, TimeUnit.SECONDS), "budget worker exited"),
                () -> assertEquals(expireBeforeEntry ? 1 : 0, entered.getCount(), "get_place latch"),
                () -> {
                    System.out.printf("%s terminated=%s entered=%s interrupted=%s secondEntries=%d%n",
                            phase, pool.isTerminated(), entered.getCount() == 0,
                            interrupted.getCount() == 0, secondEntries.get());
                    assertEquals(0, secondEntries.get(), "second operation");
                },
                () -> {
                    System.out.printf("%s writes=%d%n", phase, writes.get());
                    assertEquals(0, writes.get(), "destination writes");
                });
    }

    @Test
    void parallelAndDuplicateCacheWaitsAreBounded() {
        var budget = new ExecutionBudget(300, runtime);
        var executor = new RequestToolExecutor(call -> {
            new CountDownLatch(1).await(); return "unreachable";
        }, (call, error) -> error.toString(), ToolExecutionPolicy.declared(List.of(
                new com.autovoice.server.contracts.tools.FunctionTool("get_place", "", "{}",
                        com.autovoice.server.contracts.tools.ToolExecutionTraits.INDEPENDENT_QUERY))), runtime);
        assertThrows(TimeoutException.class, () -> budget.run(() -> executor.execute(List.of(
                new AgentToolCall("1", "get_place", "{}"),
                new AgentToolCall("2", "get_place", "{}")), budget), () -> {}));
    }

    @Test
    void zeroToolBudgetStillAllowsBoundedTextAnswer() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        var loop = new AgentLoop<>(new AgentLoop.Policy(3, 0, true), tools(calls), new Adapter() {
            public String callModel(int round, boolean allowed) {
                assertFalse(allowed); return "hello";
            }
            public List<AgentToolCall> toolCalls(String message) { return List.of(); }
        }, runtime);
        assertEquals("hello", loop.run());
        assertEquals(0, calls.get());
    }
}
