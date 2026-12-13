package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.*;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.OkHttpClient;
import okio.Buffer;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import static com.autovoice.server.skillmanager.StudioStore.*;

/** Per-case provider. Live reads require an explicitly supplied executor. */
final class StudioRunner {
    private final String key;
    private final String endpoint;
    private final OkHttpClient client = new OkHttpClient.Builder().followRedirects(false).build();

    StudioRunner(String key,String endpoint) {
        this.key = key;
        this.endpoint = endpoint;
    }

    record Event(String kind, int round, Object data) {}
    record Timing(String phase, int round, String tool, String outcome, long durationMs) {}
    record Result(List<Event> events, String reply, String status, List<String> reasons, long elapsedMs,
                  List<Timing> timings) {}

    static String block(Draft d) {
        return "\n\n[" + d.name() + "]\n" + d.instructions() + "\n关联工具 "
                + d.bindings().stream().map(Binding::name).toList();
    }

    Result evaluate(String system, List<Draft> drafts, List<Tool> catalog, Example example) throws IOException {
        return evaluate(system,drafts,catalog,example,null);
    }
    interface ReadOnly {
        McpDiscoveryClient.ReadResult read(Tool tool,JsonNode args) throws IOException,java.sql.SQLException;
    }
    Result evaluate(String system, List<Draft> drafts, List<Tool> catalog, Example example,ReadOnly reader) throws IOException {
        long start = System.nanoTime();
        var timings = new CopyOnWriteArrayList<Timing>();
        com.autovoice.server.contracts.telemetry.TelemetryRecorder recorder = (id,event) -> {
            if (!"llm_phase".equals(event.stage())) return;
            var p = event.payload();
            timings.add(new Timing((String)p.get("phase"), ((Number)p.get("round")).intValue(),
                    (String)p.get("tool"), (String)p.get("outcome"), ((Number)p.get("durationMs")).longValue()));
        };
        var events = new CopyOnWriteArrayList<Event>();
        var actual = new CopyOnWriteArrayList<String>();
        var errors = new CopyOnWriteArrayList<String>();
        var round = new java.util.concurrent.atomic.AtomicInteger();
        var prompt = new StringBuilder(system.isBlank() ? DeepSeekLlmProvider.DEFAULT_SYSTEM_PROMPT : system);
        events.add(new Event("系统提示词",0,prompt.toString()));
        List<FunctionTool> tools = new ArrayList<>();
        var resolved=resolve(drafts,catalog);
        for (var t : resolved) {
            ToolInfo spec = t.spec();
            tools.add(new FunctionTool(spec.name(),spec.description(),JSON.writeValueAsString(spec.inputSchema()),
                    new ToolExecutionTraits(true,false,false)));
        }
        for (Draft d : drafts) {
            String block = block(d);
            prompt.append(block);
            events.add(new Event("技能指令",0,Map.of("id",d.id(),"revision",d.revision(),"content",block)));
        }
        if (prompt.length()>64000) throw invalid();
        // Capture serialized request bodies only. Never copy headers or private model reasoning.
        var traced = client.newBuilder().addInterceptor(chain -> {
            int r = round.incrementAndGet();
            var buf = new Buffer();
            Objects.requireNonNull(chain.request().body()).writeTo(buf);
            events.add(new Event("实发 Prompt",r,JSON.readTree(buf.readUtf8())));
            var response = chain.proceed(chain.request());
            try {
                if (!response.isSuccessful()) {
                    events.add(new Event("模型请求失败",r,response.code()));
                } else {
                    var body = JSON.readTree(response.peekBody(2_000_000).string());
                    var choice = body.path("choices").path(0);
                    var message = choice.path("message");
                    ObjectNode output = JSON.createObjectNode();
                    output.set("content",message.path("content"));
                    output.set("tool_calls",message.path("tool_calls"));
                    output.set("finish_reason",choice.path("finish_reason"));
                    output.set("usage",body.path("usage"));
                    events.add(new Event("模型输出",r,output));
                    for (var call : message.path("tool_calls")) {
                        String n=call.path("function").path("name").asText();
                        if (tools.stream().noneMatch(t -> t.name().equals(n))) errors.add("未声明工具 "+n);
                    }
                }
                return response;
            } catch (IOException | RuntimeException failure) {
                response.close();
                throw failure;
            }
        }).build();
        ToolExecutor executor = new ToolExecutor() {
          public String execute(String name, String args) {
              return executeCall("",name,args,NavigationTrace.NONE);
          }
          public String executeCall(String id,String name,String args,NavigationTrace trace) {
            actual.add(name);
            JsonNode parsed;
            try { parsed=JSON.readTree(args); }
            catch (IOException ex) { errors.add("无效参数 "+name); throw new IllegalArgumentException("invalid arguments"); }
            events.add(new Event("调度参数",round.get(),Map.of("id",id,"name",name,"arguments",parsed)));
            if (tools.stream().anyMatch(t -> t.name().equals(name))) {
                if(reader!=null){
                    if(name.equals(example.forbiddenTool())){
                        events.add(new Event("禁调拦截 · 未外呼",round.get(),name));
                        errors.add("禁止调用 "+name);
                        throw new IllegalArgumentException("forbidden");
                    }
                    try {
                        var bound=resolved.stream().filter(t->t.spec().name().equals(name)).findFirst().orElseThrow();
                        var response=reader.read(bound,parsed);
                        events.add(new Event("MCP 真实返回",round.get(),Map.of("id",id,"name",name,
                                "source",bound.source(),"result",response.content(),"error",response.error())));
                        if(!response.error())return response.content();
                    }catch(IOException|java.sql.SQLException|RuntimeException ex){
                        events.add(new Event("只读校验或 MCP 请求失败",round.get(),name));
                    }
                    errors.add("只读调用失败 "+name);
                    throw new IllegalArgumentException("read failed");
                }
                for (var fixture:example.fixtures()) {
                    if (name.equals(fixture.name()) && fixture.arguments().equals(parsed)) {
                        String content=fixture.result().isTextual()?fixture.result().asText():fixture.result().toString();
                        events.add(new Event("MCP 固定返回",round.get(),Map.of("id",id,"name",name,
                                "result",fixture.result(),"feedback",content)));
                        return content;
                    }
                }
            }
            errors.add("未匹配固定返回 "+name);
            events.add(new Event("未命中固定数据",round.get(),Map.of("id",id,"name",name)));
            throw new IllegalArgumentException("fixture not found");
          }
        };
        String reply="";
        String status;
        try (var provider = new DeepSeekLlmProvider(traced,key,endpoint,recorder,()->tools,
                DeepSeekLlmProvider.DEFAULT_TOOL_LOOP_BUDGET_MS,executor,prompt::toString)) {
            var result = provider.chat(example.input(),new SessionContext(UUID.randomUUID().toString(),"zh-CN",Map.of()))
                    .get(45,TimeUnit.SECONDS);
            reply = Objects.toString(result.text(),"");
            if (reply.isBlank()) errors.add("未返回文本");
            if (!example.requiredTool().isBlank() && !actual.contains(example.requiredTool()))
                errors.add("未调用 "+example.requiredTool());
            if (!example.forbiddenTool().isBlank() && actual.contains(example.forbiddenTool()))
                errors.add("误调用 "+example.forbiddenTool());
            if (!reply.contains(example.expected())) errors.add("回复缺少预期文本");
            status = !errors.isEmpty() ? "失败" : example.expected().isBlank()
                    && example.requiredTool().isBlank() && example.forbiddenTool().isBlank() ? "未评测" : "通过";
        } catch (ExecutionException | TimeoutException | InterruptedException ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            status="运行异常";
            errors.add("模型调用失败或超时，请检查评测配置");
        }
        var safe = events.stream().map(e -> new Event(e.kind(),e.round(),StudioEvidence.copy(e.data()))).toList();
        return new Result(safe,StudioEvidence.copy(reply).asText(),status,errors.stream().map(StudioEvidence::mask).toList(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start),List.copyOf(timings));
    }
}
