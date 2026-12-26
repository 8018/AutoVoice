package com.autovoice.server.evaluation;

import com.autovoice.server.contracts.ToolExecutor.ToolFailure;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.skill.*;
import com.autovoice.server.contracts.skill.EvaluationContract.*;
import com.autovoice.server.skillmcp.McpToolException;
import com.autovoice.server.skillmcp.McpToolSession;
import com.autovoice.server.skillmcp.SkillConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.*;
import okio.Buffer;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.*;
import java.util.concurrent.*;

import static com.autovoice.server.evaluation.EvaluationTrace.*;

/** All final sources cross this boundary, including calls hidden by a selector or a capability. */
final class EvaluationSources implements AutoCloseable {
    private record Key(String source, String name) {}
    static final class FixtureFailure extends ToolFailure {
        FixtureFailure(String tool,String detail) { super("tool "+tool+" failed: "+detail); }
    }
    private final Map<Key,Queue<JsonNode>> fixtures = new HashMap<>();
    private final Set<Call> active = ConcurrentHashMap.newKeySet();
    private final Run<JsonNode> run;
    private final EvaluationTrace trace;
    private final OkHttpClient client;
    private final String manager;
    private final String token;
    private volatile boolean closed;

    EvaluationSources(Run<JsonNode> run, EvaluationTrace trace, OkHttpClient client, String manager, String token) {
        this.run = run;
        this.trace = trace;
        this.client = client;
        this.manager = manager;
        this.token = token;
        if (!"readonly".equals(run.mode())) {
            for (JsonNode fixture : run.fixtures()) {
                var key = new Key(fixture.path("source").asText(),fixture.path("name").asText());
                fixtures.computeIfAbsent(key,k->new ConcurrentLinkedQueue<>()).add(fixture);
            }
        }
    }

    McpToolSession session(SkillConfig cfg, RuntimeManifest.Source source) {
        var tools = new LinkedHashMap<String,FunctionTool>();
        for (var tool : source.tools()) {
            if (tools.put(tool.name(),tool) != null) throw new IllegalArgumentException("duplicate tool");
        }
        return McpToolSession.replay(cfg,tools,(name,args)-> {
            try {
                return invoke(source.id(),name,JSON.readTree(args),tools.get(name));
            } catch (IOException invalid) {
                throw reject("invalid_arguments");
            }
        });
    }

    JsonNode map(String path, Map<String,String> arguments) {
        try {
            return JSON.readTree(invoke("amap-rest",path,JSON.valueToTree(arguments),null));
        } catch (IOException invalid) { throw reject("invalid_map_response"); }
    }

    Response search(Interceptor.Chain chain) throws IOException {
        var body = new Buffer();
        var request = chain.request();
        Objects.requireNonNull(request.body()).writeTo(body);
        String data = invoke("deepseek-search",request.url().encodedPath(),JSON.readTree(body.readUtf8()),null);
        return response(request,data);
    }

    private McpToolException reject(String reason) {
        trace.fail(reason);
        return new McpToolException(reason);
    }

    // Mirror DatetimeMcpController defaults only at the fixture boundary. Keep raw
    // arguments in the trace so explicit argument assertions still see the actual call.
    static boolean matchesArguments(String source, String name, JsonNode actual, JsonNode expected) {
        if (actual.equals(expected)) return true;
        if (!"builtin-datetime".equals(source) || !"get_current_datetime".equals(name)
                || !(actual instanceof ObjectNode a) || !(expected instanceof ObjectNode b)) return false;
        return withDateDefaults(a).equals(withDateDefaults(b));
    }

    private static ObjectNode withDateDefaults(ObjectNode args) {
        ObjectNode normalized = args.deepCopy();
        if (!args.has("timezone")) normalized.put("timezone", "Asia/Shanghai");
        if (!args.has("offsetDays")) normalized.put("offsetDays", 0);
        return normalized;
    }

    private String invoke(String source, String name, JsonNode arguments, FunctionTool tool) {
        long start = System.nanoTime();
        String status = "error";
        JsonNode value = JSON.nullNode();
        try {
            if (trace.invalidFixture()) throw reject("invalid_fixture");
            if (trace.forbidden(source,name)) throw reject("forbidden");
            if (closed || Thread.currentThread().isInterrupted()) throw reject("cancelled");
            boolean error;
            if ("readonly".equals(run.mode())) {
                // Direct REST and search APIs have no manager-approved MCP identity. Fail closed.
                if (tool == null || !tool.executionTraits().readOnly() || !run.allowedTools().contains(source+"/"+name))
                    throw reject("not_approved");
                var read = read(new Read<JsonNode>(run.runId(),source,name,arguments));
                if (read.error() || read.content()==null) throw reject("read_failed");
                value = JSON.valueToTree(read.content());
                error = false;
            } else {
                var queue = fixtures.get(new Key(source,name));
                var fixture = queue == null ? null : queue.poll();
                if (fixture == null || !fixture.has("result")) throw reject("missing_fixture");
                if (!matchesArguments(source, name, arguments, fixture.get("arguments")))
                    throw reject("fixture_arguments_mismatch");
                value = fixture.get("result");
                error = fixture.path("error").asBoolean();
            }
            if (error) {
                status = "fixture_error";
                throw new FixtureFailure(name,value.isTextual() ? value.asText() : value.toString());
            }
            status = "ok";
            return value.isTextual() ? value.asText() : value.toString();
        } catch (McpToolException failure) {
            status = failure.getMessage();
            throw failure;
        } finally {
            trace.event("source",source,name,Map.of("arguments",arguments,"argumentsHash",RuntimeManifest.sha256(arguments.toString()),
                    "status",status,"result",value,"durationMs",millis(start)));
        }
    }

    private ReadResult read(Read<JsonNode> query) {
        if (manager.isBlank() || token.isBlank()) throw reject("manager_unconfigured");
        try {
            var request = new Request.Builder().url(manager+"/api/internal/evaluations/read")
                    .header("Authorization","Bearer "+token)
                    .post(RequestBody.create(JSON.writeValueAsBytes(query),APPLICATION_JSON)).build();
            var call = client.newCall(request);
            active.add(call);
            try {
                if (closed || Thread.currentThread().isInterrupted()) throw reject("cancelled");
                try (var response = call.execute()) {
                    if (!response.isSuccessful() || response.body()==null) throw reject("read_denied");
                    return JSON.readValue(response.body().byteStream(),ReadResult.class);
                }
            } finally {
                active.remove(call);
            }
        } catch (InterruptedIOException timeout) {
            throw reject("timeout");
        } catch (IOException failed) {
            throw reject("read_failed");
        }
    }

    public void close() {
        closed = true;
        active.forEach(Call::cancel);
    }
}
