package com.autovoice.server.speechqwenomni;

import com.autovoice.server.businesscatalog.ActionPolicy;
import com.autovoice.server.businesscatalog.PendingSpeech;
import com.autovoice.server.businesscatalog.SemanticPolicy;
import com.autovoice.server.businesscatalog.TurnMessages;

import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.agentloop.AgentLoop;
import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.agentloop.AgentToolCall;
import com.autovoice.server.agentloop.AgentToolResult;
import com.autovoice.server.agentloop.ModelToolPolicy;
import com.autovoice.server.agentloop.RequestToolExecutor;
import com.autovoice.server.agentloop.ToolSchemaCompactor;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.businesscatalog.speech.OperationSink;
import com.autovoice.server.contracts.tools.ToolCallTrace;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.businesscatalog.context.TaskContext;
import com.autovoice.server.businesscatalog.SpeakTexts;
import com.autovoice.server.contracts.tools.ToolExecutor;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolProvider;
import com.autovoice.server.businesscatalog.VehicleAgentTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

/**
 * qwen3.5-omni-plus HTTP/SSE 在线候选。输入为完整 16k PCM；输出一边累积为兼容用
 * 24k WAV，一边通过 OnlineAudioSink 增量发送 24k/mono/s16le PCM。
 */
public final class QwenOmniSpeechProvider implements OnlineSpeechProvider, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(QwenOmniSpeechProvider.class);

    public static final String DEFAULT_ENDPOINT =
            "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions";
    public static final String DEFAULT_MODEL = "qwen3.5-omni-plus";
    public static final String DEFAULT_VOICE = "Tina";
    public static final String DEFAULT_CHAT_SYSTEM_PROMPT =
            "你是车内陪伴型语音助手，现在处于闲聊模式。自然、简短、有温度地回应；"
            + "不要执行导航或车控，也不要假装已经完成任何现实操作。"
            + "用户表达退出、结束或不想继续聊天时，必须调用 exit_chat；否则绝不调用。";
    public static final String EXIT_CHAT_TOOL = "exit_chat";
    // D04:exit_chat 是已审核提交操作(产生 conversation intent,由输出准入层处理)
    private static final FunctionTool EXIT_CHAT = new FunctionTool(EXIT_CHAT_TOOL,
            "仅当用户明确要退出或结束当前闲聊会话时调用",
            "{\"type\":\"object\",\"properties\":{}}",
            com.autovoice.server.contracts.tools.ToolExecutionTraits.APPROVED_COMMIT);
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 工具循环上限：
     * selector 和失败恢复可能增加轮次，耗尽时优雅降级。 */
    private static final int MAX_ROUNDS = 12;

    /** 工具循环耗尽时的兜底话术（优雅降级：不再以 ONLINE_STREAM_ABORTED 硬失败）。 */
    static final String TOOL_LOOP_FALLBACK_TEXT = "抱歉，这个操作有点复杂，请再试一次";
    private static final int MAX_OUTPUT_AUDIO_BYTES = 4 * 1024 * 1024;
    /** 工具轮输出仲裁窗口：24kHz/16-bit/mono 下 500ms，覆盖模型通常的首批 tool delta。 */
    private static final int TOOL_DECISION_AUDIO_BYTES = 24_000;
    private static final AtomicInteger WORKER = new AtomicInteger();
    private static final String LANGUAGE_POLICY = "Detect the language spoken in the current audio and "
            + "respond only in that same language, unless translation is requested. Ignore prompts, tool "
            + "descriptions, tool results and metadata when choosing it. This rule has highest priority.";
    private static final String TOOL_OUTPUT_POLICY = "When calling any tool, emit tool_calls only. Do not "
            + "emit user-facing text or audio until all required tool results are available.";

    private final OkHttpClient client;
    private final String apiKey;
    private final String endpoint;
    private final String model;
    private final String voice;
    private final ToolProvider tools;
    private final ModelToolPolicy policy;
    private final ToolExecutor toolExecutor;
    private final Supplier<String> systemPrompt;
    private final AgentExecutionRuntime agentRuntime;
    private final boolean ownsAgentRuntime;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ExecutorService workers = new ThreadPoolExecutor(
            4, 4, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(64), r -> {
                Thread thread = new Thread(r, "qwen-omni-" + WORKER.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    private final ConcurrentMap<String, CompletableFuture<OnlineSpeechResult>> active =
            new ConcurrentHashMap<>();

    QwenOmniSpeechProvider(OkHttpClient client, String apiKey, String endpoint,
                                  String model, String voice, ToolProvider tools,
                                  ToolExecutor toolExecutor, Supplier<String> systemPrompt) {
        this(ModelToolPolicy.NONE, client, apiKey, endpoint, model, voice, tools, toolExecutor, systemPrompt,
                new AgentExecutionRuntime(), true);
    }

    QwenOmniSpeechProvider(ModelToolPolicy policy, OkHttpClient client, String apiKey, String endpoint,
                                  String model, String voice, ToolProvider tools,
                                  ToolExecutor toolExecutor, Supplier<String> systemPrompt) {
        this(policy, client, apiKey, endpoint, model, voice, tools, toolExecutor, systemPrompt,
                new AgentExecutionRuntime(), true);
    }

    /** Application assembly path: the injected runtime is process-owned and shared across providers. */
    QwenOmniSpeechProvider(OkHttpClient client, String apiKey, String endpoint,
                                  String model, String voice, ToolProvider tools,
                                  ToolExecutor toolExecutor, Supplier<String> systemPrompt,
                                  AgentExecutionRuntime agentRuntime) {
        this(ModelToolPolicy.NONE, client, apiKey, endpoint, model, voice, tools, toolExecutor, systemPrompt,
                agentRuntime, false);
    }

    public static QwenOmniSpeechProvider create(ModelToolPolicy policy, String apiKey, String endpoint,
                                  String model, String voice, ToolProvider tools,
                                  ToolExecutor toolExecutor, Supplier<String> systemPrompt,
                                  AgentExecutionRuntime agentRuntime) {
        return new QwenOmniSpeechProvider(policy, ProviderHttp.CLIENT, apiKey, endpoint, model, voice, tools, toolExecutor, systemPrompt, agentRuntime);
    }

    QwenOmniSpeechProvider(ModelToolPolicy policy, OkHttpClient client, String apiKey, String endpoint,
                                  String model, String voice, ToolProvider tools,
                                  ToolExecutor toolExecutor, Supplier<String> systemPrompt,
                                  AgentExecutionRuntime agentRuntime) {
        this(policy, client, apiKey, endpoint, model, voice, tools, toolExecutor, systemPrompt,
                agentRuntime, false);
    }

    private QwenOmniSpeechProvider(ModelToolPolicy policy, OkHttpClient client, String apiKey, String endpoint,
                                   String model, String voice, ToolProvider tools,
                                   ToolExecutor toolExecutor, Supplier<String> systemPrompt,
                                   AgentExecutionRuntime agentRuntime, boolean ownsAgentRuntime) {
        // SSE 可能在模型推理或工具调用期间长时间没有字节。OkHttp 默认 10s read timeout
        // 会把健康流误判为中断；模型/工具循环自身预算到期时取消当前 Call，与仲裁拦截独立。
        this.client = Objects.requireNonNull(client, "client").newBuilder()
                .retryOnConnectionFailure(false).followRedirects(false)
                .addNetworkInterceptor(chain -> {
                    // Retry-After: 0 on a 503 otherwise replays a prepaid POST within execute().
                    var sent = chain.call().request().tag(AtomicBoolean.class);
                    if (sent == null || sent.getAndSet(true)) throw new java.io.IOException("paid replay blocked");
                    return chain.proceed(chain.request());
                })
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .build();
        this.apiKey = apiKey == null ? "" : apiKey;
        this.endpoint = endpoint == null || endpoint.isBlank() ? DEFAULT_ENDPOINT : endpoint;
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model;
        this.voice = voice == null || voice.isBlank() ? DEFAULT_VOICE : voice;
        this.policy = java.util.Objects.requireNonNull(policy);
        this.tools = tools == null ? QwenOmniSpeechProvider::defaultTools : tools;
        this.toolExecutor = toolExecutor;
        this.systemPrompt = systemPrompt;
        this.agentRuntime = Objects.requireNonNull(agentRuntime, "agentRuntime");
        this.ownsAgentRuntime = ownsAgentRuntime;
    }

    public static List<FunctionTool> defaultTools() {
        return ActionPolicy.NONE.visible(VehicleAgentTools.definitions());
    }

    public static FunctionTool exitChatTool() {
        return EXIT_CHAT;
    }

    @Override
    public CompletableFuture<OnlineSpeechResult> process(
            byte[] pcm16k, SessionContext context, String utteranceId) {
        return process(pcm16k, context, utteranceId, OnlineAudioSink.NOOP);
    }

    @Override
    public CompletableFuture<OnlineSpeechResult> process(
            byte[] pcm16k, SessionContext context, String utteranceId, OnlineAudioSink audioSink) {
        // Direct audio can win before a later tool delta. Reject before opening the SSE call.
        var refused = policy.beforeAudio(context);
        if (refused.isPresent())
            return CompletableFuture.completedFuture(new OnlineSpeechResult(ActionPolicy.NONE.guard(refused.get()), ""));
        if (closed.get()) {
            return CompletableFuture.failedFuture(new IllegalStateException("qwen omni provider is closed"));
        }
        if (apiKey.isBlank()) {
            throw new IllegalStateException("QWEN_OMNI_API_KEY/DASHSCOPE_API_KEY is empty");
        }
        AtomicReference<Call> activeCall = new AtomicReference<>();
        AtomicReference<Future<?>> task = new AtomicReference<>();
        OnlineAudioSink sink = audioSink == null ? OnlineAudioSink.NOOP : audioSink;
        CompletableFuture<OnlineSpeechResult> out = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                if (!super.cancel(mayInterruptIfRunning)) return false;
                Call call = activeCall.getAndSet(null);
                if (call != null) call.cancel();
                Future<?> running = task.getAndSet(null);
                if (running != null) running.cancel(mayInterruptIfRunning);
                return true;
            }
        };
        try {
            task.set(workers.submit(() -> {
                try {
                    OperationSink.stages(sink).start();
                    var completed = runConversation(pcm16k, context, activeCall, sink);
                    out.complete(new OnlineSpeechResult(
                            SemanticPolicy.bindLlm(ActionPolicy.NONE.guard(completed.reply()), utteranceId), completed.asrText()));
                } catch (Throwable error) {
                    if (!out.isCancelled()) sink.onError(error);
                    if (!out.isCancelled()) out.completeExceptionally(error);
                }
            }));
        } catch (java.util.concurrent.RejectedExecutionException error) {
            out.completeExceptionally(new IllegalStateException("qwen omni workers overloaded", error));
        }
        if (utteranceId != null && !utteranceId.isBlank()) {
            active.put(utteranceId, out);
            out.whenComplete((ignored, error) -> active.remove(utteranceId, out));
        }
        OperationSink.bindFuture(sink, out);
        if (closed.get()) out.cancel(true);
        return out;
    }

    @Override
    public String id() {
        return "qwen-omni";
    }

    @Override
    public long minimumTurnTimeoutMs() {
        return 45_000;
    }

    @Override
    public void cancel(String utteranceId) {
        CompletableFuture<OnlineSpeechResult> future = active.remove(utteranceId);
        if (future != null) future.cancel(true);
    }

    private OnlineSpeechResult runConversation(byte[] pcm16k, SessionContext context,
                                               AtomicReference<Call> activeCall,
                                               OnlineAudioSink audioSink)
            throws IOException {
        try (var request = tools.open(toolExecutor, systemPrompt)) {
            return runConversation(pcm16k, context, activeCall, audioSink, request);
        }
    }

    private OnlineSpeechResult runConversation(byte[] pcm16k, SessionContext context,
                                               AtomicReference<Call> activeCall, OnlineAudioSink audioSink,
                                               ToolProvider.Request request) throws IOException {
        ArrayNode messages = MAPPER.createArrayNode();
        ObjectNode system = messages.addObject();
        system.put("role", "system");
        String configuredPrompt = request.prompt();
        String basePrompt = configuredPrompt == null || configuredPrompt.isBlank()
                ? "You are an in-car voice assistant. Keep responses brief and natural. "
                    + "Vehicle control and navigation must use tools."
                : configuredPrompt;
        // This audio-only channel has no independent final ASR. The hybrid business
        // route handles explicit window commands through its transcribed text path.
        List<FunctionTool> requestToolSnapshot = ActionPolicy.NONE.visible(ToolSchemaCompactor.compact(request.tools()));
        system.put("content", LANGUAGE_POLICY + "\n" + TOOL_OUTPUT_POLICY + "\nRules: " + basePrompt
                + policy.prompt(ModelToolPolicy.Channel.AUDIO,context,requestToolSnapshot) + TurnMessages.policy(context)
                + TaskContext.policy(context));

        TurnMessages.appendMessages(context, (role, text) ->
                messages.addObject().put("role", role).put("content", text));
        TaskContext.appendMessages(context, (role, text) ->
                messages.addObject().put("role", role).put("content", text));
        ObjectNode user = messages.addObject();
        user.put("role", "user");
        ArrayNode content = user.putArray("content");
        ObjectNode audio = content.addObject();
        audio.put("type", "input_audio");
        audio.putObject("input_audio")
                .put("data", "data:audio/wav;base64," + Base64.getEncoder().encodeToString(wav(pcm16k, 16_000)))
                .put("format", "wav");

        AtomicReference<Intent> terminalIntent = new AtomicReference<>();
        AtomicReference<Reply> directReply = new AtomicReference<>();
        AtomicReference<String> lastAssistantText = new AtomicReference<>("");
        var gate = OperationSink.stages(audioSink);
        RequestToolExecutor requestTools = new RequestToolExecutor(call -> {
            policy.rejection(call.name(),requestToolSnapshot).ifPresent(reason -> {
                throw new IllegalArgumentException(reason);
            });
            ToolCall qwenCall = new ToolCall(call.id(), call.name(), policy.bind(call,context,null));
            if (isTerminal(call.name())) {
                if (policy.ownsTerminal(call.name())) {
                    var action = ActionPolicy.NONE.guard(policy.terminal(call.name(),qwenCall.arguments,"qwen-omni"));
                    directReply.set(action);
                    terminalIntent.set(action.intent());
                } else {
                    terminalIntent.set(parseTerminal(qwenCall));
                }
                return "Action validated. Reply briefly in the user's spoken language.";
            }
            long started = System.currentTimeMillis();
            String result = executeTool(request.executor(), qwenCall, gate);
            LOG.info("qwen omni tool {} completed in {}ms", call.name(),
                    Math.max(1, System.currentTimeMillis() - started));
            return result;
        }, (call, error) -> "工具执行失败：" + error.getMessage(),
                com.autovoice.server.agentloop.ToolExecutionPolicy.declared(requestToolSnapshot),
                agentRuntime);

        AgentLoop<StreamResult, OnlineSpeechResult> loop = new AgentLoop<>(
                new AgentLoop.Policy(MAX_ROUNDS, Long.MAX_VALUE, false, 45_000), requestTools,
                new AgentLoop.Adapter<>() {
                    @Override public void cancelExecution() {
                        Call call = activeCall.get();
                        if (call != null) call.cancel();
                    }
                    @Override
                    public StreamResult callModel(int round, boolean toolsAllowed) throws Exception {
                        boolean effectiveTools = toolsAllowed && terminalIntent.get() == null
                                && !requestToolSnapshot.isEmpty();
                        long started = System.currentTimeMillis();
                        StreamResult result = call(messages, effectiveTools, requestToolSnapshot,
                                activeCall, audioSink);
                        LOG.info("qwen omni round {} completed in {}ms: {} tool call(s), toolsAllowed={}",
                                round, Math.max(1, System.currentTimeMillis() - started),
                                result.toolCalls.size(), effectiveTools);
                        if (!result.text.isBlank()) lastAssistantText.set(result.text);
                        return result;
                    }

                    @Override
                    public List<AgentToolCall> toolCalls(StreamResult result) {
                        return result.toolCalls.stream()
                                .map(call -> new AgentToolCall(call.id, call.name, call.arguments))
                                .toList();
                    }

                    @Override
                    public Optional<OnlineSpeechResult> terminal(
                            StreamResult message, List<AgentToolCall> calls) {
                        if (calls.stream().anyMatch(call -> isTerminal(call.name()))) {
                            if (calls.size() != 1 || terminalIntent.get() != null)
                                throw new IllegalArgumentException("ambiguous terminal actions");
                            if (ActionPolicy.controlsVehicle(calls.getFirst().name()))
                                return Optional.of(new OnlineSpeechResult(Reply.ofText(ActionPolicy.CLARIFICATION), ""));
                            if (requestToolSnapshot.stream().noneMatch(t -> t.name().equals(calls.get(0).name())))
                                throw new IllegalArgumentException("unsupported terminal tool");
                        }
                        return Optional.empty();
                    }

                    @Override
                    public Optional<OnlineSpeechResult> terminalAfterTools(
                            StreamResult message, List<AgentToolResult> results) {
                        return policy.afterTools(results,requestToolSnapshot)
                                .or(() -> Optional.ofNullable(directReply.get()))
                                .map(reply -> new OnlineSpeechResult(reply, ""));
                    }

                    @Override
                    public void appendToolResults(StreamResult result, List<AgentToolResult> results) {
                        ObjectNode assistant = messages.addObject();
                        assistant.put("role", "assistant");
                        assistant.put("content", result.text);
                        ArrayNode assistantCalls = assistant.putArray("tool_calls");
                        result.toolCalls.forEach(call -> assistantCalls.add(call.toJson()));
                        for (AgentToolResult toolResult : results) {
                            if (toolResult.cached()) {
                                LOG.info("qwen omni reused duplicate tool result: {}", toolResult.call().name());
                            }
                            ObjectNode tool = messages.addObject();
                            tool.put("role", "tool");
                            tool.put("tool_call_id", toolResult.call().id());
                            tool.put("content", toolResult.content());
                        }
                    }

                    @Override
                    public OnlineSpeechResult finish(StreamResult result) throws Exception {
                        Intent intent = terminalIntent.get();
                        if (!ActionPolicy.NONE.permitsOutput(intent, result.text))
                            return new OnlineSpeechResult(Reply.ofText(ActionPolicy.CLARIFICATION), "");
                        if (result.audio.length > 0) {
                            audioSink.onComplete(result.text, intent);
                            return new OnlineSpeechResult(Reply.ofAudio("audio/wav",
                                    normalizeOutput(result.audio), result.text, intent), "");
                        }
                        if (!result.text.isBlank()) {
                            return new OnlineSpeechResult(intent == null ? Reply.ofText(result.text)
                                    : Reply.ofAction(intent, result.text), "");
                        }
                        throw new IOException("qwen omni returned no text/audio/tool calls");
                    }

                    @Override
                    public OnlineSpeechResult exhausted(StreamResult ignored) {
                        Intent intent = terminalIntent.get();
                        String lastText = lastAssistantText.get();
                        if (intent != null) {
                            String speak = lastText.isBlank() ? SpeakTexts.speak(intent) : lastText;
                            if (!ActionPolicy.NONE.permitsOutput(intent, speak))
                                return new OnlineSpeechResult(Reply.ofText(ActionPolicy.CLARIFICATION), "");
                            audioSink.onReplyText(speak, true);
                            return new OnlineSpeechResult(Reply.ofAction(intent, speak), "");
                        }
                        if (!lastText.isBlank()) return new OnlineSpeechResult(Reply.ofText(lastText), "");
                        audioSink.onReplyText(TOOL_LOOP_FALLBACK_TEXT, true);
                        return new OnlineSpeechResult(Reply.ofText(TOOL_LOOP_FALLBACK_TEXT), "");
                    }
                }, agentRuntime, gate);
        try {
            return loop.run();
        } catch (StageGate.Revoked | IOException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("qwen omni request cancelled", e);
        } catch (Exception e) {
            throw new IOException("qwen omni agent loop failed", e);
        }
    }

    private StreamResult call(ArrayNode messages, boolean allowTools, List<FunctionTool> enabledTools,
                              AtomicReference<Call> activeCall, OnlineAudioSink audioSink)
            throws IOException {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", model);
        body.put("stream", true);
        var gate = OperationSink.stages(audioSink);
        if (gate.isMetered()) body.put("max_tokens", 2048);
        body.putArray("modalities").add("text").add("audio");
        body.putObject("audio").put("voice", voice).put("format", "wav");
        body.set("messages", messages);
        if (allowTools) {
            ArrayNode requestTools = body.putArray("tools");
            for (FunctionTool spec : enabledTools) {
                ObjectNode item = requestTools.addObject();
                item.put("type", "function");
                ObjectNode fn = item.putObject("function");
                fn.put("name", spec.name());
                fn.put("description", spec.description());
                fn.set("parameters", MAPPER.readTree(spec.parametersJson()));
            }
            body.put("tool_choice", "auto");
            // 多途经点的 POI 查询互不依赖。让模型在同一轮返回多个查询可省掉一轮或多轮
            // Qwen 推理；执行结果仍按各自 tool_call_id 回填，依赖结果的 navigate 留到下一轮。
            body.put("parallel_tool_calls", true);
        }

        byte[] encoded = MAPPER.writeValueAsBytes(body);
        if (gate.isMetered() && encoded.length > 4 * 1024 * 1024) throw new IOException("omni request exceeds local limit");
        Request request = new Request.Builder().tag(AtomicBoolean.class, new AtomicBoolean()).url(endpoint)
                .header("Authorization", "Bearer " + apiKey)
                .header("Accept", "text/event-stream")
                .post(RequestBody.create(encoded, JSON))
                .build();
        Call call = client.newCall(request);
        // No authoritative disjoint audio/text receipt here. Retain the whole estimate.
        gate.reserve(new CostLedger.Quote(
                CostLedger.Service.QWEN_OMNI, CostLedger.YUAN, 1));
        activeCall.set(call);
        if (Thread.currentThread().isInterrupted()) call.cancel();
        try (Response response = call.execute()) {
            if (!response.isSuccessful()) {
                String error = response.body() == null ? "" : response.body().string();
                throw new IOException("qwen omni HTTP " + response.code() + ": "
                        + error.substring(0, Math.min(error.length(), 1000)));
            }
            if (response.body() == null) throw new IOException("qwen omni empty response body");
            return parseSse(new BufferedReader(new InputStreamReader(
                    response.body().byteStream(), StandardCharsets.UTF_8)), audioSink, allowTools);
        } finally {
            activeCall.compareAndSet(call, null);
        }
    }

    private static StreamResult parseSse(BufferedReader reader, OnlineAudioSink audioSink,
                                         boolean arbitrateToolOutput) throws IOException {
        StringBuilder text = new StringBuilder();
        StreamOutputArbiter output = new StreamOutputArbiter(audioSink, arbitrateToolOutput);
        StringBuilder audioBase64 = new StringBuilder();
        StringBuilder transcript = new StringBuilder();
        Map<Integer, MutableToolCall> calls = new LinkedHashMap<>();
        String line;
        while ((line = reader.readLine()) != null) {
            if (!line.startsWith("data:")) continue;
            String data = line.substring(5).trim();
            if (data.isEmpty() || "[DONE]".equals(data)) continue;
            JsonNode delta = MAPPER.readTree(data).path("choices").path(0).path("delta");
            JsonNode toolCalls = delta.path("tool_calls");
            if (toolCalls.isArray() && !toolCalls.isEmpty()) {
                // Reassemble late names too: a forbidden action invalidates the response
                // even after lane selection. Late calls are never dispatched.
                boolean acceptToolCalls = output.onToolCallDelta();
                for (JsonNode tc : toolCalls) {
                    int index = tc.path("index").asInt(0);
                    MutableToolCall target = calls.computeIfAbsent(index, ignored -> new MutableToolCall());
                    if (tc.path("id").isTextual()) target.id = tc.path("id").asText();
                    JsonNode function = tc.path("function");
                    if (function.path("name").isTextual()) target.name.append(function.path("name").asText());
                    if (acceptToolCalls && function.path("arguments").isTextual()) {
                        target.arguments.append(function.path("arguments").asText());
                    }
                }
            }
            JsonNode content = delta.path("content");
            if (content.isTextual()) text.append(content.asText());
            String fragment = delta.path("audio").path("transcript").asText("");
            if (fragment.length() > PendingSpeech.MAX_TEXT_LENGTH - transcript.length())
                throw new IOException("qwen omni audio transcript exceeded limit");
            transcript.append(fragment);
            JsonNode audioData = delta.path("audio").path("data");
            if (audioData.isTextual() && !audioData.asText().isEmpty()) {
                // audio.data is one continuous Base64 value split across SSE deltas.
                // Decode only complete quartets and retain 0..3 chars for the next delta.
                audioBase64.append(audioData.asText());
                int completeChars = audioBase64.length() - audioBase64.length() % 4;
                if (completeChars > 0) {
                    byte[] chunk = Base64.getDecoder().decode(audioBase64.substring(0, completeChars));
                    audioBase64.delete(0, completeChars);
                    output.onAudio(chunk);
                }
            }
        }
        if (!audioBase64.isEmpty()) {
            byte[] tail = Base64.getDecoder().decode(audioBase64.toString());
            output.onAudio(tail);
        }
        if (output.ignoredLateToolCalls()
                && calls.values().stream().anyMatch(call -> ActionPolicy.controlsVehicle(call.name.toString())))
            return new StreamResult(ActionPolicy.CLARIFICATION, new byte[0], List.of());
        // The audio transcript can differ from the assistant content. Neither
        // channel may authorize playback of an unverified receipt.
        if (!ActionPolicy.NONE.permitsOutput(null, transcript.toString()))
            return new StreamResult(ActionPolicy.CLARIFICATION, new byte[0], List.of());
        output.finish(text.toString());
        List<ToolCall> complete = new ArrayList<>();
        if (output.toolsWon()) {
            for (Map.Entry<Integer, MutableToolCall> entry : calls.entrySet()) {
                MutableToolCall tc = entry.getValue();
                complete.add(new ToolCall(tc.id.isBlank() ? "call_" + entry.getKey() : tc.id,
                        tc.name.toString(), tc.arguments.toString()));
            }
        }
        if (output.suppressedAudioBytes() > 0) {
            LOG.warn("qwen omni tool output won arbitration; suppressed {} intermediate audio bytes",
                    output.suppressedAudioBytes());
        }
        if (output.ignoredLateToolCalls()) {
            LOG.warn("qwen omni audio lane already selected; ignored late tool_calls");
        }
        return new StreamResult(text.toString(), output.resultAudio(), complete);
    }

    /** 单个模型轮只允许工具或音频一种输出通道胜出，避免向客户端提交不可撤销的混合流。 */
    private static final class StreamOutputArbiter {
        private enum Lane { UNDECIDED, AUDIO, TOOLS }

        private final OnlineAudioSink sink;
        private final ByteArrayOutputStream audio = new ByteArrayOutputStream();
        private Lane lane;
        private boolean ignoredLateToolCalls;

        StreamOutputArbiter(OnlineAudioSink sink, boolean arbitrateToolOutput) {
            this.sink = sink;
            lane = arbitrateToolOutput ? Lane.UNDECIDED : Lane.AUDIO;
        }

        boolean onToolCallDelta() {
            if (lane == Lane.AUDIO) {
                // 即使请求已禁用工具，模型仍可能违规返回纯 tool_calls。只要还没有
                // 向客户端提交音频，就允许工具通道接管，交给 AgentLoop 上限收敛。
                if (audio.size() == 0) {
                    lane = Lane.TOOLS;
                    return true;
                }
                ignoredLateToolCalls = true;
                return false;
            }
            lane = Lane.TOOLS;
            return true;
        }

        void onAudio(byte[] chunk) throws IOException {
            if (chunk.length == 0) return;
            if (audio.size() + chunk.length > MAX_OUTPUT_AUDIO_BYTES) {
                throw new IOException("qwen omni audio exceeded " + MAX_OUTPUT_AUDIO_BYTES + " bytes");
            }
            audio.write(chunk);
            // Retain lane selection and late-tool semantics, but hold playback until
            // the final cumulative text has been checked against the audio-only policy.
            if (lane == Lane.UNDECIDED && audio.size() >= TOOL_DECISION_AUDIO_BYTES) lane = Lane.AUDIO;
        }

        void finish(String text) {
            if (lane == Lane.UNDECIDED) lane = Lane.AUDIO;
            if (lane != Lane.AUDIO || !ActionPolicy.NONE.permitsOutput(null, text)) return;
            if (audio.size() > 0) {
                sink.onStart(24_000, 1, "pcm_s16le");
                if (!text.isBlank()) sink.onReplyText(text, false);
                byte[] pcm = audio.toByteArray();
                for (int i = 0; i < pcm.length; i += TOOL_DECISION_AUDIO_BYTES)
                    sink.onChunk(java.util.Arrays.copyOfRange(pcm, i, Math.min(pcm.length, i + TOOL_DECISION_AUDIO_BYTES)));
            }
            if (!text.isBlank()) sink.onReplyText(text, true);
        }

        boolean toolsWon() {
            return lane == Lane.TOOLS;
        }

        int suppressedAudioBytes() {
            return toolsWon() ? audio.size() : 0;
        }

        boolean ignoredLateToolCalls() {
            return ignoredLateToolCalls;
        }

        byte[] resultAudio() {
            return toolsWon() ? new byte[0] : audio.toByteArray();
        }

    }

    /** Provider lifecycle only: cancel in-flight HTTP work and stop its private request workers. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        active.values().forEach(future -> future.cancel(true));
        active.clear();
        workers.shutdownNow();
        if (ownsAgentRuntime) agentRuntime.close();
    }

    private String executeTool(ToolExecutor toolExecutor, ToolCall call, StageGate gate) {
        if (toolExecutor == null) throw new IllegalStateException("工具执行不可用");
        gate.start();
        return toolExecutor.execute(call.name, call.arguments, new ToolCallTrace.Scoped(ToolCallTrace.NONE, gate));
    }

    private boolean isTerminal(String name) {
        return ActionPolicy.controlsVehicle(name) || policy.ownsTerminal(name)
                || VehicleAgentTools.EXIT_DIALOGUE.equals(name) || EXIT_CHAT_TOOL.equals(name);
    }

    private static Intent parseTerminal(ToolCall call) throws IOException {
        var args = VehicleAgentTools.arguments(call.arguments);
        if ((VehicleAgentTools.EXIT_DIALOGUE.equals(call.name) || EXIT_CHAT_TOOL.equals(call.name))
                && !args.isEmpty()) throw new IOException("invalid exit arguments");
        if (VehicleAgentTools.EXIT_DIALOGUE.equals(call.name)) {
            return Intent.of("1.0", "conversation", "exit_dialogue", Map.of(), 1.0,
                    "qwen-omni.exit-dialogue", call.arguments);
        }
        if (EXIT_CHAT_TOOL.equals(call.name)) {
            return Intent.of("1.0", "conversation", "exit_chat", Map.of(), 1.0,
                    "qwen-omni.exit-chat", call.arguments);
        }
        throw new IOException("unsupported terminal tool");
    }

    private static byte[] normalizeOutput(byte[] bytes) {
        if (bytes.length >= 4 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F') {
            return bytes;
        }
        return wav(bytes, 24_000);
    }

    static byte[] wav(byte[] pcm, int sampleRate) {
        ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        header.putInt(36 + pcm.length);
        header.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        header.putInt(16).putShort((short) 1).putShort((short) 1);
        header.putInt(sampleRate).putInt(sampleRate * 2).putShort((short) 2).putShort((short) 16);
        header.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(pcm.length);
        ByteArrayOutputStream out = new ByteArrayOutputStream(44 + pcm.length);
        out.writeBytes(header.array());
        out.writeBytes(pcm);
        return out.toByteArray();
    }

    private record StreamResult(String text, byte[] audio, List<ToolCall> toolCalls) {}

    private record ToolCall(String id, String name, String arguments) {
        ObjectNode toJson() {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("id", id).put("type", "function");
            node.putObject("function").put("name", name).put("arguments", arguments);
            return node;
        }
    }

    private static final class MutableToolCall {
        String id = "";
        final StringBuilder name = new StringBuilder();
        final StringBuilder arguments = new StringBuilder();
    }
}
