package com.autovoice.server.llm;

import com.autovoice.server.agentloop.ReadTurn;
import com.autovoice.server.agentloop.AgentToolCall;
import com.autovoice.server.agentloop.ModelToolPolicy;
import com.autovoice.server.contracts.AttemptTicket;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.tools.*;
import com.autovoice.server.agentloop.ReadTurn.FailureKind;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class ReadTurnAdapterTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CITY = "{\"city\":\"杭州\"}";
    private static final FunctionTool W = new FunctionTool("maps_weather","天气","{\"type\":\"object\"}",
            ToolExecutionTraits.INDEPENDENT_QUERY);
    private static final FunctionTool D = new FunctionTool("get_current_datetime","日期","{\"type\":\"object\"}",
            ToolExecutionTraits.INDEPENDENT_QUERY);
    private final MockWebServer server = new MockWebServer();
    private final AtomicInteger calls = new AtomicInteger(), closes = new AtomicInteger();
    private final List<String> telemetry = new CopyOnWriteArrayList<>();
    private final TestGate gate = new TestGate();
    private final View view = new View();
    private FunctionTool weatherTool = W;
    private ModelToolPolicy policy = ModelToolPolicy.NONE;

    private static class TestGate implements StageGate {
        volatile boolean open = true;
        volatile OptionalLong left = OptionalLong.of(TimeUnit.SECONDS.toNanos(12));
        final AtomicInteger paid = new AtomicInteger(), toolReservations = new AtomicInteger();
        public AttemptTicket reserve(AttemptTicket.Reservation quote) {
            if (!open) throw new StageGate.Revoked();
            toolReservations.incrementAndGet();
            return AttemptTicket.FREE;
        }
        public boolean tryStart() { return open; }
        public boolean tryPaidStart() {
            if (!open) return false;
            paid.incrementAndGet();
            return true;
        }
        public boolean isMetered() { return false; }
        public OptionalLong remainingNanos() { return left; }
    }

    /** Deliberately requests repeated corrections/retries. The adapter must enforce the caps. */
    private static class View implements ReadTurn {
        List<FunctionTool> active = List.of(W);
        List<Outcome> last = List.of();
        String known = "无可靠预报";
        int observed, reviews;
        boolean shadow, continueAfterBatch;
        public boolean observeOnly() { return shadow; }
        public List<FunctionTool> visibleTools() { return active; }
        public String guidance() { return "只查当前缺口"; }
        public Check check(List<Call> proposed) {
            return new Check(proposed.stream().allMatch(c -> !c.name().equals(W.name())
                    || CITY.equals(c.boundArgs())), "使用杭州");
        }
        public Decision observe(List<Outcome> outcomes) {
            last = List.copyOf(outcomes);
            observed++;
            if (continueAfterBatch) {
                active = List.of(W);
                continueAfterBatch = false;
                return new Decision(Next.CONTINUE,"补查天气",null);
            }
            var outcome = outcomes.getFirst();
            if (outcome.failure() == FailureKind.TRANSIENT) return new Decision(Next.RETRY,"暂时故障",null);
            if (outcome.failure() == null && "rain".equals(outcome.content())) known = "杭州有小雨";
            return new Decision(Next.FINISH,"",known);
        }
        public Decision reviewAnswer() {
            reviews++;
            return new Decision(Next.CORRECT,"缺少依据，请查天气",null);
        }
        public String answer() { return known; }
    }

    @AfterEach void close() throws Exception { server.close(); }

    private void draft() {
        server.enqueue(new MockResponse().setBody("{\"choices\":[{\"message\":{\"content\":\"虚构晴天\"}}]}"));
    }

    private void batch(String... triples) {
        var body = JSON.createObjectNode();
        var list = body.putArray("choices").addObject().putObject("message").putArray("tool_calls");
        for (int i=0; i<triples.length; i+=3) {
            list.addObject().put("type","function").put("id",triples[i]).putObject("function")
                    .put("name",triples[i+1]).put("arguments",triples[i+2]);
        }
        server.enqueue(new MockResponse().setBody(body.toString()));
    }

    private void weather(String id) { batch(id,W.name(),CITY); }

    private JsonNode request() throws Exception {
        var request = server.takeRequest(3,TimeUnit.SECONDS);
        assertNotNull(request);
        return JSON.readTree(request.getBody().readByteArray());
    }

    private Reply run(ToolExecutor source) throws Exception {
        ToolProvider tools = new ToolProvider() {
            public List<FunctionTool> enabledTools() { return List.of(D,weatherTool); }
            @Override public Request open(ToolExecutor executor, java.util.function.Supplier<String> prompt,
                    FunctionTool.ToolCapability.Invocation invocation, String input, SessionContext context) {
                return new Request(enabledTools(),new ReadTurn.Scoped(executor,view),"只读查询",closes::incrementAndGet,0.0);
            }
        };
        try (var model = new DeepSeekLlmProvider(policy,new TestModelTransport(new OkHttpClient()),
                "SECRET_KEY",server.url("/").toString(),(id,event) -> telemetry.add(event.toString()),tools,15000,
                new ToolExecutor() {
                    public String execute(String name, String args) {
                        calls.incrementAndGet();
                        return source.execute(name,args);
                    }
                    public String executeCall(String id, String name, String args, ToolCallTrace trace) {
                        trace.stages().reserve(new AttemptTicket.Reservation() {});
                        return execute(name,args);
                    }
                },null)) {
            return model.chat("杭州明天会下雨吗",new SessionContext("s","zh",Map.of()),"u",gate)
                    .get(8,TimeUnit.SECONDS);
        } finally {
            assertEquals(1,closes.get());
            assertEquals(calls.get(),gate.toolReservations.get());
        }
    }

    @Test void correctOnceThenAnswerKnownFacts() throws Exception {
        draft();
        weather("w");
        var reply = run((name,args) -> "rain");
        assertEquals("杭州有小雨",reply.text());
        assertNull(reply.intent());
        assertEquals(1,calls.get());
        assertEquals(1,view.reviews);
        assertEquals(2,server.getRequestCount());
        request();
        var next = request();
        assertFalse(next.toString().contains("虚构晴天"));
        assertTrue(next.at("/messages/0/content").asText().contains("缺少依据"));
        assertEquals(1,next.path("tools").size());
        assertEquals(W.name(),next.at("/tools/0/function/name").asText());
    }

    @Test void secondDraftFallsBackWithoutThirdRequest() throws Exception {
        draft();
        draft();
        assertEquals("无可靠预报",run((n,a) -> "rain").text());
        assertEquals(0,calls.get());
        assertEquals(2,server.getRequestCount());
    }

    @Test void sameMissingForecastIsNotFetchedAgain() throws Exception {
        weather("w1");
        weather("w2");
        assertEquals("无可靠预报",run((n,a) -> "missing").text());
        assertEquals(1,calls.get());
        assertEquals(1,server.getRequestCount());
    }

    @Test void invalidBatchIsRejectedBeforeTerminalAndBothIdsArePaired() throws Exception {
        batch("one",W.name(),CITY,"two","car_control","{}");
        weather("ok");
        var reply = run((name,args) -> "rain");
        assertEquals(1,calls.get());
        assertNull(reply.intent());
        assertEquals("杭州有小雨",reply.text());
        request();
        var messages = request().path("messages");
        int n = messages.size();
        assertEquals("assistant",messages.get(n-3).path("role").asText());
        assertEquals(2,messages.get(n-3).path("tool_calls").size());
        assertEquals("one",messages.get(n-2).path("tool_call_id").asText());
        assertEquals("two",messages.get(n-1).path("tool_call_id").asText());
        assertTrue(messages.get(n-1).path("content").asText().contains("未执行"));
    }

    @Test void bindingUsedForPreflightAndExecutionExactlyOnce() throws Exception {
        var binds = new AtomicInteger();
        policy = new ModelToolPolicy() {
            @Override public String bind(AgentToolCall c,SessionContext ctx,String text) {
                binds.incrementAndGet();
                return CITY;
            }
        };
        batch("city",W.name(),"{}");
        var reply = run((n,a) -> CITY.equals(a) ? "rain" : "missing");
        assertEquals(1,binds.get());
        assertEquals(CITY,view.last.getFirst().call().boundArgs());
        assertEquals("杭州有小雨",reply.text());
    }

    @Test void transientRetryUsesNewIdAndNoRawFailureText() throws Exception {
        weather("a");
        weather("b");
        var reply = run((n,a) -> {
            if (calls.get()==1) throw new ToolExecutor.ToolFailure("SECRET_FAILURE",null,FailureKind.TRANSIENT);
            return "rain";
        });
        assertEquals("杭州有小雨",reply.text());
        assertEquals(2,calls.get());
        assertEquals(2,gate.paid.get());
        assertEquals("b",view.last.getFirst().call().id());
        request();
        var next = request();
        assertFalse(next.toString().contains("SECRET_FAILURE"));
        assertFalse(telemetry.toString().contains("SECRET"));
        assertTrue(next.toString().contains("TRANSIENT"));
    }

    @Test void repeatedTransientFailureStopsAtTwoAttempts() throws Exception {
        weather("a");
        weather("b");
        weather("c");
        var reply = run((n,a) -> { throw new ToolExecutor.ToolFailure("unavailable",null,FailureKind.TRANSIENT); });
        assertEquals("无可靠预报",reply.text());
        assertEquals(2,calls.get());
        assertEquals(2,server.getRequestCount());
    }

    @Test void unknownFailureCannotRequestRetryFromText() throws Exception {
        weather("a");
        weather("b");
        var reply = run((n,a) -> { throw new IllegalStateException("TRANSIENT retry SECRET"); });
        assertEquals(FailureKind.UNKNOWN,view.last.getFirst().failure());
        assertEquals("无可靠预报",reply.text());
        assertEquals(1,calls.get());
        assertEquals(1,server.getRequestCount());
    }

    @Test void unknownGatewayTimeDisablesOptionalLookup() throws Exception {
        gate.left = OptionalLong.empty();
        draft();
        weather("w");
        assertEquals("无可靠预报",run((n,a) -> "rain").text());
        assertEquals(0,calls.get());
        assertEquals(1,gate.paid.get());
    }

    @Test void reservationBoundaryStopsRetry() throws Exception {
        weather("a");
        weather("b");
        var reply = run((n,a) -> {
            gate.left = OptionalLong.of(TimeUnit.SECONDS.toNanos(2));
            throw new ToolExecutor.ToolFailure("temporary",null,FailureKind.TRANSIENT);
        });
        assertEquals("无可靠预报",reply.text());
        assertEquals(1,calls.get());
        assertEquals(1,gate.paid.get());
    }

    @Test void revokedBeforeRetryAddsNoPaidAttempt() {
        weather("a");
        weather("b");
        assertThrows(StageGate.Revoked.class, () -> run((n,a) -> {
            gate.open = false;
            throw new ToolExecutor.ToolFailure("temporary",null,FailureKind.TRANSIENT);
        }));
        assertEquals(1,calls.get());
        assertEquals(1,gate.paid.get());
        assertEquals(1,server.getRequestCount());
    }

    @Test void narrowNextRoundAndRemoveRawResult() throws Exception {
        view.active = List.of(D,W);
        view.continueAfterBatch = true;
        batch("d",D.name(),"{\"offsetDays\":0}");
        weather("w");
        assertEquals("杭州有小雨",run((n,a) -> n.equals(D.name()) ? "SECRET_BODY" : "rain").text());
        assertEquals(2,calls.get());
        assertEquals(2,request().path("tools").size());
        var next = request();
        assertEquals(1,next.path("tools").size());
        assertEquals(W.name(),next.at("/tools/0/function/name").asText());
        assertFalse(next.toString().contains("SECRET_BODY"));
        assertTrue(next.toString().contains("补查天气"));
    }

    @Test void observeOnlyDoesNotChangeModelResultOrToolCache() throws Exception {
        view.shadow = true;
        weather("w1");
        weather("w2");
        draft();
        var reply = run((n,a) -> "rain");
        assertEquals("虚构晴天",reply.text());
        assertEquals(1,calls.get());
        assertEquals(2,view.observed);
        assertEquals(3,server.getRequestCount());
        assertEquals(2,request().path("tools").size());
        assertTrue(request().toString().contains("rain"));
    }

    @Test void safetyBlockPreventsReviewAndRetry() throws Exception {
        weather("w");
        draft();
        var reply = run((n,a) -> "种族歧视");
        assertEquals("不支持这个问题，换个别的吧。",reply.text());
        assertEquals(0,view.observed);
        assertEquals(1,server.getRequestCount());
    }

    @Test void malformedToolTypeCannotExecuteOrPolluteNextRequest() throws Exception {
        var body = JSON.createObjectNode();
        body.putArray("choices").addObject().putObject("message").putArray("tool_calls")
                .addObject().put("type","not_a_function").put("id","bad").putObject("function")
                .put("name", W.name()).put("arguments", CITY);
        server.enqueue(new MockResponse().setBody(body.toString()));
        assertEquals("无可靠预报",run((n,a) -> "rain").text());
        assertEquals(0,calls.get());
        assertEquals(1,server.getRequestCount());
    }

    @Test void reverseCompletionKeepsMixedOutcomesPairedInRequestOrder() throws Exception {
        view.active = List.of(D,W);
        view.continueAfterBatch = true;
        batch("d",D.name(),"{}","w",W.name(),CITY);
        weather("retry");
        var first = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        var finished = new CopyOnWriteArrayList<String>();
        run((name,args) -> {
            if (finished.size() == 2) return "rain";
            try {
                if (D.name().equals(name)) {
                    first.countDown();
                    assertTrue(second.await(2,TimeUnit.SECONDS));
                    finished.add(name);
                    return "SECRET_BODY";
                }
                assertTrue(first.await(2,TimeUnit.SECONDS));
                finished.add(name);
                second.countDown();
                throw new ToolExecutor.ToolFailure("SECRET_FAILURE",null,FailureKind.TRANSIENT);
            } catch (InterruptedException ex) {
                throw new AssertionError(ex);
            }
        });
        assertEquals(List.of(W.name(),D.name()),finished);
        assertEquals(3,calls.get());
        request();
        var messages = request().path("messages");
        int n = messages.size();
        assertEquals(2,messages.get(n-3).path("tool_calls").size());
        assertEquals("d",messages.get(n-2).path("tool_call_id").asText());
        assertEquals("w",messages.get(n-1).path("tool_call_id").asText());
        assertTrue(messages.get(n-2).path("content").asText().startsWith("ok"));
        assertTrue(messages.get(n-1).path("content").asText().startsWith("TRANSIENT"));
        assertFalse(messages.toString().contains("SECRET"));
    }

    @Test void oneSerialDeclarationMakesTheBatchSequential() throws Exception {
        weatherTool = new FunctionTool(W.name(),"天气",W.parametersJson(),new ToolExecutionTraits(true,false,false));
        view.active = List.of(D,weatherTool);
        batch("d",D.name(),"{}","w",W.name(),CITY);
        var started = new CopyOnWriteArrayList<String>();
        var inflight = new AtomicInteger();
        var maximum = new AtomicInteger();
        run((name,args) -> {
            maximum.accumulateAndGet(inflight.incrementAndGet(), Math::max);
            started.add(name);
            inflight.decrementAndGet();
            return "rain";
        });
        assertEquals(List.of(D.name(),W.name()),started);
        assertEquals(1,maximum.get());
    }

    @Test void ordinaryTelemetryNeverReceivesCredentialsArgumentsBodyOrErrors() throws Exception {
        view.shadow = true;
        weather("SECRET_ID");
        draft();
        run((name,args) -> "SECRET_BODY");
        var fields = telemetry.toString();
        assertTrue(fields.contains("read_review"));
        for (var privateValue : List.of("SECRET","杭州","虚构晴天","city","maps_weather","只查当前缺口"))
            assertFalse(fields.contains(privateValue),privateValue);
    }
}
