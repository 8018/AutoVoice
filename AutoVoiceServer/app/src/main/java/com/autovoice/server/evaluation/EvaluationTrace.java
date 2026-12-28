package com.autovoice.server.evaluation;
import com.autovoice.server.agentloop.ReadTurn;
import com.autovoice.server.contracts.tools.ToolExecutor;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.contracts.tools.ToolCallTrace;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.dialogue.Reply;

import com.autovoice.server.contracts.tools.FunctionTool.ToolCapability;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolProvider;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.skill.*;
import com.autovoice.server.contracts.skill.EvaluationContract.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import okio.Buffer;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** One run's in-memory trace. Raw model messages and transport headers never leave the worker. */
final class EvaluationTrace {
    static final ObjectMapper JSON = new ObjectMapper();
    static final MediaType APPLICATION_JSON = MediaType.get("application/json");
    private final long started = System.nanoTime();
    private final Run<JsonNode> run;
    private final List<Event<JsonNode>> events = new CopyOnWriteArrayList<>();
    private final List<String> hashes = new CopyOnWriteArrayList<>();
    private final Map<String,Long> timings = new ConcurrentHashMap<>();
    private final Set<String> failures = new CopyOnWriteArraySet<>();
    private final CountDownLatch requestClosed = new CountDownLatch(1);
    private volatile Map<String,ToolExecutionTraits> permissions = Map.of();
    private JsonNode finalFrame;

    void downlink(String encoded) throws IOException {
        finalFrame = JSON.readTree(encoded);
        if (finalFrame.path("payload").has("navigationProposal")) {
            // Validate the raw contract before masking query references and coordinates for Studio.
            com.autovoice.protocol.navigation.NavigationWire.parse(finalFrame.path("type").asText(),
                    JSON.convertValue(finalFrame.path("payload"),Map.class));
            timings.put("candidateMs",millis(started));
        }
    }

    EvaluationTrace(Run<JsonNode> run) { this.run = run; }

    static long millis(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start); }

    void event(String kind, String source, String name, Object data) {
        events.add(new Event<JsonNode>(kind,hashes.size(),EvaluationEvidence.mask(source),EvaluationEvidence.mask(name),
                JSON.valueToTree(EvaluationEvidence.copy(data))));
    }

    void fail(String reason) { failures.add(reason); }

    boolean invalidFixture() {
        return failures.contains("missing_fixture") || failures.contains("fixture_arguments_mismatch")
                || failures.contains("invalid_map_response");
    }

    boolean forbidden(String source,String name) {
        return run.forbiddenTools().contains(name) || run.forbiddenTools().contains(source+"/"+name);
    }

    ToolProvider trace(ToolProvider provider) {
        return new ToolProvider() {
            public List<FunctionTool> enabledTools() { return provider.enabledTools(); }
            public Request open(ToolExecutor executor, Supplier<String> prompt) {
                return open(executor,prompt,null);
            }
            public Request open(ToolExecutor executor, Supplier<String> prompt, ToolCapability.Invocation invocation) {
                return open(executor, prompt, invocation, null, null);
            }
            @Override public Request open(ToolExecutor executor, Supplier<String> prompt,
                                          ToolCapability.Invocation invocation, String input, SessionContext context) {
                var current = provider.open(executor,prompt,invocation,input,context);
                try {
                    permissions = current.tools().stream().collect(Collectors.toUnmodifiableMap(
                            FunctionTool::name,FunctionTool::executionTraits));
                    event("context","","",Map.of("hash",RuntimeManifest.sha256(List.of(run.context(),run.history(),
                            run.clock()).toString()),"permissions",permissions,"version",run.manifest().snapshotVersion()));
                    ToolExecutor monitored = new ToolExecutor() {
                        public String execute(String name,String args) { return executeCall("",name,args,ToolCallTrace.NONE); }
                        public String executeCall(String id,String name,String args,ToolCallTrace trace) {
                            long start = System.nanoTime();
                            String result = "";
                            String status = "error";
                            try {
                                var input = JSON.readTree(args);
                                String tool = "mcp_tools_execute".equals(name) ? input.path("name").asText() : name;
                                // Source policies are also checked at the innermost transport.
                                if ((forbidden("",name) && name.startsWith("mcp_tools_"))
                                        || (forbidden("",tool) && "resolve_navigation".equals(tool))) {
                                    fail("forbidden");
                                    throw new ToolFailure("forbidden");
                                }
                                result = current.executor().executeCall(id,name,args,trace);
                                status = "ok";
                                return result;
                            } catch (ToolFailure error) {
                                // A scripted provider error can be a deliberate failure-recovery test.
                                if (!(error instanceof EvaluationSources.FixtureFailure)
                                        && !(error.getCause() instanceof EvaluationSources.FixtureFailure)) fail("tool_error");
                                throw error;
                            } catch (IOException ex) {
                                fail("invalid_arguments");
                                throw new ToolFailure("invalid_arguments");
                            } finally {
                                event("dispatch","",name,Map.of("id",id,"argumentsHash",RuntimeManifest.sha256(args),
                                        "status",status,"resultHash",RuntimeManifest.sha256(result),"durationMs",millis(start)));
                            }
                        }
                    };
                    var scoped = ReadTurn.from(current).<ToolExecutor>map(view ->
                            new ReadTurn.Scoped(monitored, view)).orElse(monitored);
                    return new Request(current.tools(),scoped,current.prompt(),() -> {
                        try { current.close(); }
                        finally { requestClosed.countDown(); }
                    }, current.temperature());
                } catch (RuntimeException invalid) {
                    current.close();
                    requestClosed.countDown();
                    throw invalid;
                }
            }
        };
    }

    void checkRelease(com.autovoice.server.skillmcp.RegistrySnapshot snapshot) throws InterruptedException {
        // Cancellation completes the public future before the interrupted model worker exits its lease.
        if (!snapshot.isIdle()) requestClosed.await(1,TimeUnit.SECONDS);
        int remaining = snapshot.activeLeases();
        event("lease","","",Map.of("active",remaining));
        if (remaining != 0) fail("lease_not_released");
    }

    Response model(Interceptor.Chain chain) throws IOException {
        if (invalidFixture()) throw new IOException("invalid fixture");
        long start = System.nanoTime();
        var request = chain.request();
        var bytes = new Buffer();
        Objects.requireNonNull(request.body()).writeTo(bytes);
        String body = bytes.readUtf8();
        hashes.add(RuntimeManifest.sha256(body));
        JsonNode payload = JSON.readTree(body);
        List<String> tools = new ArrayList<>();
        payload.path("tools").forEach(tool -> tools.add(tool.at("/function/name").asText()));
        for (var message : payload.path("messages")) {
            if ("tool".equals(message.path("role").asText()))
                event("feedback","","",Map.of("id",message.path("tool_call_id").asText(),
                        "hash",RuntimeManifest.sha256(message.path("content").asText())));
        }
        Response response;
        if ("replay".equals(run.mode())) {
            var turn = run.modelTurns().path(hashes.size()-1);
            if (turn.isMissingNode()) {
                fail("missing_model_turn");
                throw new IOException("missing model turn");
            }
            response = response(request,turn.toString());
        } else {
            response = chain.proceed(request);
        }
        try {
            timings.putIfAbsent("firstSignalMs",millis(started));
            event("model","",payload.path("model").asText(),Map.of("tools",tools,"status",response.code(),
                    "requestHash",hashes.getLast(),"durationMs",millis(start)));
            if (response.isSuccessful()) {
                JsonNode message = JSON.readTree(response.peekBody(2_000_000).string()).at("/choices/0/message");
                for (var call : message.path("tool_calls")) {
                    var fn = call.path("function");
                    String name = fn.path("name").asText();
                    if (!name.matches("[A-Za-z0-9_.-]{1,128}")) name = "invalid";
                    String arguments = fn.path("arguments").asText("{}");
                    event("call","",name,Map.of("id",call.path("id").asText(),"arguments",JSON.readTree(arguments)));
                    if (forbidden("",name)) fail("forbidden");
                    ToolExecutionTraits traits = permissions.get(name);
                    if (!tools.contains(name) || traits == null || !traits.readOnly() && !traits.approvedOperation())
                        fail("undeclared_or_disabled_tool");
                }
            }
            return response;
        } catch (IOException | RuntimeException e) {
            response.close();
            throw e;
        }
    }

    static Response response(Request request, String body) {
        return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(ResponseBody.create(body,APPLICATION_JSON)).build();
    }

    Result<JsonNode> finish(Reply reply) {
        var output = JSON.createObjectNode();
        if (reply != null) {
            output.put("kind",reply.kind()).put("text",reply.text()).put("speakText",reply.speakText());
            output.set("dialogue",JSON.valueToTree(reply.dialogue()));
            output.set("intent",JSON.valueToTree(reply.intent()));
            if ("pending".equalsIgnoreCase(Objects.toString(reply.text(),"").strip())
                    || reply.intent()!=null && "pending".equals(reply.intent().intent())) fail("pending_only");
        } else if (failures.isEmpty()) fail("no_reply");
        timings.put("elapsedMs",millis(started));
        String status = failures.isEmpty() ? "ok" : failures.contains("timeout") ? "timeout" :
                failures.contains("cancelled") ? "cancelled" : "failed";
        return new Result<JsonNode>(run.manifest()==null ? "" : run.manifest().contentHash(),List.copyOf(hashes),List.copyOf(events),
                JSON.valueToTree(EvaluationEvidence.copy(finalFrame == null ? output : finalFrame)),Map.copyOf(timings),status,List.copyOf(failures));
    }
}
