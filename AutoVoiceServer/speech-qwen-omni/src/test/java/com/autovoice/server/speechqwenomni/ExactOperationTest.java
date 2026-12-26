package com.autovoice.server.speechqwenomni;

import com.autovoice.server.navigationmodel.NavigationModelPolicy;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.dialogue.Reply;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import com.autovoice.server.businesscatalog.speech.OperationSink;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExactOperationTest {

    private final MockWebServer server = new MockWebServer();

    @AfterEach
    void close() throws Exception {
        server.close();
    }
    private QwenOmniSpeechProvider provider(com.autovoice.server.contracts.tools.ToolExecutor executor) {
        // D04:内置工具(已审核提交)+ exit_chat + weather(已审核只读)的完整测试清单
        return new QwenOmniSpeechProvider(NavigationModelPolicy.INSTANCE, new OkHttpClient(), "test-key", server.url("/chat").toString(),
                null, null,
                () -> {
                    var tools = new java.util.ArrayList<>(
                            com.autovoice.server.businesscatalog.VehicleAgentTools.definitions());
                    tools.add(QwenOmniSpeechProvider.exitChatTool());
                    tools.add(new com.autovoice.server.contracts.tools.FunctionTool("weather", "天气", "{\"type\":\"object\"}",
                            com.autovoice.server.contracts.tools.ToolExecutionTraits.INDEPENDENT_QUERY));
                    return tools;
                },
                executor, () -> "测试");
    }

    private static SessionContext context() {
        return new SessionContext("s1", "zh-CN", Map.of());
    }

    private static MockResponse sse(String... events) {
        StringBuilder body = new StringBuilder();
        for (String event : events) body.append("data: ").append(event).append("\n\n");
        body.append("data: [DONE]\n\n");
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body.toString());
    }

    private static String delta(String field, String value) {
        return "{\"choices\":[{\"delta\":{\"" + field + "\":\"" + value + "\"}}]}";
    }

    @Test void hybridChatPreservesGateWhenOnlyStageAdmissionIsRevoked() throws Exception {
        var valid = new java.util.concurrent.atomic.AtomicBoolean(true);
        var tools = new AtomicInteger();
        var registrations = new AtomicInteger();
        var owner = new OperationSink.Authority() {
            public void accept(Runnable cancel) { registrations.incrementAndGet(); }
            public boolean active() { return valid.get(); }
            public boolean commit(Runnable change) {
                if (!active()) return false;
                change.run();
                return true;
            }
            public boolean prepareTravel(OperationSink.Travel task, Runnable register) { return false; }
        };
        var release = new CompletableFuture<Void>().orTimeout(8,TimeUnit.SECONDS);
        server.setDispatcher(new okhttp3.mockwebserver.Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) {
                release.join();
                return sse("""
                        {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"t","function":{"name":"weather","arguments":"{}"}}]}}]}
                        """.strip());
            }
        });
        try (var chat = provider((name,args) -> { tools.incrementAndGet(); return "late"; });
             var hybrid = new HybridBusinessChatSpeechProvider((pcm,ctx) -> "业务",
                     (t,c) -> CompletableFuture.completedFuture(Reply.ofText("business")),chat)) {
            hybrid.processText(HybridBusinessChatSpeechProvider.ENTER_CHAT_PHRASE,context(),"enter").join();
            var result = hybrid.process(new byte[]{1,2},context(),"old",(OperationSink) () -> owner,
                    com.autovoice.server.contracts.OnlineAsrSink.NOOP);
            assertNotNull(server.takeRequest(4,TimeUnit.SECONDS));
            valid.set(false);
            release.complete(null);
            var error = org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> result.get(4,TimeUnit.SECONDS));
            assertTrue(error.getCause() instanceof com.autovoice.server.contracts.StageGate.Revoked);
            assertEquals(0,tools.get());
            assertEquals(1,server.getRequestCount());
            assertEquals(1,registrations.get());
        } finally {
            release.complete(null);
        }
    }

    @Test void pausedOldCancellationOnlyStopsItsOwnHttpCall() throws Exception {
        checkOverlap(true, context());
    }

    @Test void oldCloseAfterAnotherOwnerRegistersOnlyStopsOldHttpCall() throws Exception {
        checkOverlap(false, new SessionContext("s1", "zh-CN", Map.of(), "other", "", 0, 0, 0));
    }

    private void checkOverlap(boolean pauseFirst, SessionContext other) throws Exception {
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var oldHandle = new AtomicReference<Runnable>();
        var nextHandle = new AtomicReference<Runnable>();
        var replies = new AtomicInteger();
        var errors = new AtomicInteger();
        OperationSink oldSink = () -> oldHandle::set;
        OperationSink nextSink = () -> nextHandle::set;
        server.setDispatcher(new okhttp3.mockwebserver.Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                if (!release.await(8, TimeUnit.SECONDS)) return new MockResponse().setResponseCode(504);
                return sse(delta("content", "ok"));
            }
        });
        try (var chat = provider((name, args) -> "unused");
             var hybrid = new HybridBusinessChatSpeechProvider((pcm, ctx) -> "业务",
                     (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText("business")), chat)) {
            hybrid.processText(HybridBusinessChatSpeechProvider.ENTER_CHAT_PHRASE, context(), "enter").join();
            var old = hybrid.process(new byte[]{1,2}, context(), "same", oldSink,
                    com.autovoice.server.contracts.OnlineAsrSink.NOOP);
            assertNotNull(server.takeRequest(3, TimeUnit.SECONDS));
            Runnable cancel = () -> {
                entered.countDown();
                try { assertTrue(resume.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
                oldHandle.get().run();
                oldHandle.get().run();
            };
            var closing = pauseFirst ? CompletableFuture.runAsync(cancel) : null;
            if (pauseFirst) assertTrue(entered.await(2, TimeUnit.SECONDS));
            var next = hybrid.process(new byte[]{3,4}, other, "same", nextSink,
                    com.autovoice.server.contracts.OnlineAsrSink.NOOP);
            var observed = next.whenComplete((result, error) -> {
                if (error != null) errors.incrementAndGet();
                else replies.incrementAndGet();
            });
            assertNotNull(server.takeRequest(3, TimeUnit.SECONDS));
            assertNotNull(nextHandle.get());
            resume.countDown();
            if (closing != null) closing.get(3, TimeUnit.SECONDS);
            else cancel.run();
            assertTrue(old.isCancelled());
            assertFalse(next.isDone());
            release.countDown();
            assertEquals("ok", observed.get(5, TimeUnit.SECONDS).reply().text());
            assertEquals(1, replies.get());
            assertEquals(0, errors.get());
        } finally {
            release.countDown();
            resume.countDown();
        }
    }

    @Test void cancellingOldBusinessStageCannotCancelNewChat() throws Exception {
        var pending = new CompletableFuture<Reply>();
        var routed = new CountDownLatch(1);
        try (var chat = provider((name, args) -> "unused");
             var hybrid = new HybridBusinessChatSpeechProvider((pcm, ctx) -> "业务", (text, ctx) -> {
                 routed.countDown();
                 return pending;
             }, chat)) {
            var old = hybrid.process(new byte[]{1,2}, context(), "same");
            assertTrue(routed.await(3, TimeUnit.SECONDS));
            hybrid.processText(HybridBusinessChatSpeechProvider.ENTER_CHAT_PHRASE, context(), "enter").join();
            var release = new CountDownLatch(1);
            server.setDispatcher(new okhttp3.mockwebserver.Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    if (!release.await(5, TimeUnit.SECONDS)) return new MockResponse().setResponseCode(504);
                    return sse(delta("content", "ok"));
                }
            });
            var next = hybrid.process(new byte[]{1,2}, context(), "same");
            assertTrue(server.takeRequest(3, TimeUnit.SECONDS) != null);
            old.cancel(true);
            release.countDown();
            assertEquals("ok", next.get(5, TimeUnit.SECONDS).reply().text());
        }
    }
}
