package com.autovoice.server.llm;

import com.autovoice.server.agentloop.AgentLoop;
import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.agentloop.AgentToolCall;
import com.autovoice.server.agentloop.AgentToolResult;
import com.autovoice.server.navigation.NavigationCandidateReplies;
import com.autovoice.server.agentloop.RequestToolExecutor;
import com.autovoice.server.navigation.NavigationRequestContext;
import com.autovoice.server.agentloop.ToolSchemaCompactor;
import com.autovoice.server.contracts.FunctionTool;
import com.autovoice.server.contracts.NavigationTrace;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.LlmProvider;
import com.autovoice.server.contracts.Reply;
import com.autovoice.server.contracts.SemanticCandidate;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.SlotValue;
import com.autovoice.server.contracts.SpeakTexts;
import com.autovoice.server.contracts.ToolExecutor;
import com.autovoice.server.contracts.ToolProvider;
import com.autovoice.server.contracts.ToolCapability;
import com.autovoice.server.contracts.VehicleAgentTools;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.contracts.telemetry.TelemetryStages;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Call;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * DeepSeek（OpenAI 兼容 chat/completions）云端 LLM 适配器，带 function calling 与多轮工具循环。
 *
 * <p>请求：POST {@link #DEFAULT_ENDPOINT}，头 {@code Authorization: Bearer &lt;apiKey&gt;}，
 * Content-Type {@code application/json; charset=utf-8}，body = OpenAI 兼容 messages
 * （system 提示词 + user 文本，工具轮追加 assistant tool_calls / tool 结果消息）
 * + {@code tools}（car_control skill + 注入的 MCP 工具）+ {@code stream:false}。</p>
 *
 * <p>多轮工具循环（spec §6）：最多 {@link #MAX_LLM_ROUNDS} 次 LLM 调用。第 1-N-1 次带 tools
 * （toolLoopBudgetMs 预算内）；第 N 次（最后）不带 tools 强制直答。模型与工具共享有限执行预算，
 * 到期停止追加调用并取消当前模型请求。模型调用终局工具（{@code car_control} /
 * {@code navigate}）→ 立即终局（action 回复，不续轮）；MCP 工具 → {@link ToolExecutor#execute}
 * （异常 → 错误文本作为 tool_result 回 LLM 续轮）；无 tools 的调用仍返回 tool_calls →
 * {@link LlmException}。</p>
 *
 * <p>响应解析（两条路）：</p>
 * <ul>
 *   <li>模型调用终局工具 → 解析 {@code tool_calls[].function.arguments} JSON
 *       （car_control: domain/action/temperature；navigate: poiname/lat/lon）→ {@link Intent}
 *       → {@link Reply#ofAction(Intent, String)}（speakText 按 domain/action 模板生成，
 *       不依赖模型自由文本）；</li>
 *   <li>无工具调用（闲聊/拒识）→ {@code choices[0].message.content} →
 *       {@link Reply#ofText(String)}。</li>
 * </ul>
 *
 * <p>错误语义：IO 异常（网络失败/超时）包装为 {@link RuntimeException}，HTTP 非 2xx
 * 抛 {@link LlmException}；工具调用解析失败（参数不完整、无 tools 仍调工具）抛
 * {@link LlmException} —— 均在 supplyAsync lambda 内包装使 future 异常完成，
 * 由调用方（SegmentPipeline）safety 兜底收敛。</p>
 */
public final class DeepSeekLlmProvider implements LlmProvider, AutoCloseable {

    /** DeepSeek OpenAI 兼容端点默认地址。 */
    public static final String DEFAULT_ENDPOINT = "https://api.deepseek.com/chat/completions";

    /** 模型/工具循环预算（毫秒）：超时停止追加调用并取消当前模型请求。
     * resolve_navigation 已把多地点搜索/补坐标合并为一轮；预算仍为慢 MCP 和降级链路留余量。 */
    public static final long DEFAULT_TOOL_LOOP_BUDGET_MS = 20_000;

    /** 单次 chat 的最大 LLM 调用轮数（最后 1 轮不带 tools 强制直答）。
     * 正常导航一轮 resolve_navigation 后直接返回候选；7 轮兼容其他工具与失败恢复。 */
    static final int MAX_LLM_ROUNDS = 7;

    /** OpenAI 兼容 model 名。 */
    public static final String MODEL = "deepseek-flash";

    /** 系统提示词：车控指令 → car_control 工具，其余口语回答。 */
    public static final String DEFAULT_SYSTEM_PROMPT =
            "你是车载语音助手。仅车窗调用 car_control，空调由独立服务处理，不得声称已经执行空调操作；导航遵守本轮提供的工具与候选确认规则。"
                    + "其他回答简短自然，不超过两句。";

    /** Platform prompt may change, but the local lifecycle control contract is non-configurable. */
    static final String DIALOGUE_CONTROL_POLICY =
            "\n用户明确要求退出或结束当前语音对话时必须调用 exit_dialogue；"
                    + "不要用它退出导航或其他业务。";

    /** 车控 skill：结构化语义由模型以工具调用产出（skill 定义见 {@link #defaultTools()}）。 */
    static final String TOOL_NAME = VehicleAgentTools.CAR_CONTROL;

    /** 导航 skill：目的地由模型以工具调用产出（spec §4.2）。 */
    static final String NAVIGATE_TOOL_NAME = VehicleAgentTools.NAVIGATE;

    /** 退出当前普通语音对话；由客户端会话状态机执行，不关闭应用。 */
    static final String EXIT_DIALOGUE_TOOL_NAME = VehicleAgentTools.EXIT_DIALOGUE;
    static final String PLAN_TRAVEL_TOOL_NAME = VehicleAgentTools.PLAN_TRAVEL;

    /** intent.source 值：LLM 工具调用产出的意图。 */
    static final String INTENT_SOURCE = "llm.car_control";

    /** navigate intent 的 source 值。 */
    static final String NAVIGATE_INTENT_SOURCE = "llm.navigate";

    /** 槽位名（与端侧 RuleNluProvider / shared contracts 对齐）。 */
    static final String SLOT_TEMPERATURE = SpeakTexts.SLOT_TEMPERATURE;

    /** 导航槽位名（与 intent.schema.json 的 navigate action 对齐）。 */
    static final String SLOT_POINAME = SpeakTexts.SLOT_POINAME;
    static final String SLOT_LAT = "lat";
    static final String SLOT_LON = "lon";
    /** 导航途经点槽位名（多目的地"先去A再去B"：string 槽承载 [{poiname,lat,lon}] JSON 文本）。 */
    static final String SLOT_WAYPOINTS = SpeakTexts.SLOT_WAYPOINTS;

    static final String HEADER_AUTHORIZATION = "Authorization";

    private static final long CALL_TIMEOUT_MS = 10_000;
    private static final String BEARER_PREFIX = "Bearer ";
    private static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json; charset=utf-8");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AtomicInteger WORKER_SEQ = new AtomicInteger();
    private static final int DEFAULT_WORKERS = 4;
    private static final int DEFAULT_QUEUE_CAPACITY = 32;

    private final OkHttpClient client;
    private final String apiKey;
    private final String endpoint;
    /** 链路事件记录器（Task 4 插桩：llm；telemetry 禁用时是 Noop）。 */
    private final TelemetryRecorder recorder;
    /** 注入 LLM 的启用工具（car_control + MCP 工具合并；Task 9 起）。 */
    private final ToolProvider tools;
    /** MCP 工具执行器；null（4 参构造器）时工具结果回固定"不可用"文本。 */
    private final ToolExecutor executor;
    /** 工具循环预算（毫秒）；0 表示不进行任何工具轮（首轮即直答）。 */
    private final long toolLoopBudgetMs;
    /** system 提示词提供者（平台化配置）；null 或返回 null/空白 → 回退 {@link #DEFAULT_SYSTEM_PROMPT}。 */
    private final Supplier<String> systemPrompt;
    /** 阻塞 HTTP/MCP 工具循环使用专用有界池，避免占用 JVM common pool。 */
    private final ExecutorService executorService;
    private final java.util.concurrent.ScheduledThreadPoolExecutor deadlines = createDeadlineScheduler();

    private static java.util.concurrent.ScheduledThreadPoolExecutor createDeadlineScheduler() {
        var scheduler = new java.util.concurrent.ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "deepseek-deadline");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }
    /** D06b:在途 chat 请求登记;close 排空给出确定性终态。 */
    private final java.util.Set<CompletableFuture<Reply>> pending = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
    private final AgentExecutionRuntime agentRuntime;
    private final boolean ownsAgentRuntime;

    /**
     * 默认工具集：car_control 车控 skill + navigate 导航 skill。
     *
     * @return 两个终局 {@link FunctionTool}
     */
    public static List<FunctionTool> defaultTools() {
        return VehicleAgentTools.definitions();
    }

    /**
     * 单轮适配器（与 Task 9 之前行为一致）：默认工具 + 默认预算 + 无 executor。
     *
     * @param endpoint DeepSeek 接口地址；测试注入 MockWebServer URL，生产用 {@link #DEFAULT_ENDPOINT}
     * @param recorder 链路事件记录器（Task 4 起）。llm 事件按调用方透传的 utteranceId 记录
     *                 （时间线"大模型"阶段与 llm_reply 聚合列依赖此贯通）。
     */
    public DeepSeekLlmProvider(OkHttpClient client, String apiKey, String endpoint,
                               TelemetryRecorder recorder) {
        this(client, apiKey, endpoint, recorder, DeepSeekLlmProvider::defaultTools,
                DEFAULT_TOOL_LOOP_BUDGET_MS, null, null, new AgentExecutionRuntime(), true);
    }

    /**
     * 多轮工具循环适配器（Task 9 起）。
     *
     * @param endpoint DeepSeek 接口地址；测试注入 MockWebServer URL，生产用 {@link #DEFAULT_ENDPOINT}
     * @param recorder 链路事件记录器
     * @param tools 注入 LLM 的工具提供者；null 时用 {@link #defaultTools()}
     * @param toolLoopBudgetMs 工具循环预算（毫秒）；0 表示首轮即直答（不带 tools），负数按 0 处理
     * @param executor 工具执行器；null 时工具调用以固定"不可用"文本回 LLM
     * @param systemPrompt system 提示词提供者；null 或返回 null/空白时回退内置默认文案
     */
    public DeepSeekLlmProvider(OkHttpClient client, String apiKey, String endpoint, TelemetryRecorder recorder,
                               ToolProvider tools, long toolLoopBudgetMs, ToolExecutor executor,
                               Supplier<String> systemPrompt) {
        this(client, apiKey, endpoint, recorder, tools, toolLoopBudgetMs, executor, systemPrompt,
                new AgentExecutionRuntime(), true);
    }

    /** Application assembly path: the injected runtime is process-owned and shared across providers. */
    public DeepSeekLlmProvider(OkHttpClient client, String apiKey, String endpoint, TelemetryRecorder recorder,
                               ToolProvider tools, long toolLoopBudgetMs, ToolExecutor executor,
                               Supplier<String> systemPrompt, AgentExecutionRuntime agentRuntime) {
        this(client, apiKey, endpoint, recorder, tools, toolLoopBudgetMs, executor, systemPrompt,
                agentRuntime, false);
    }

    private DeepSeekLlmProvider(OkHttpClient client, String apiKey, String endpoint,
                                TelemetryRecorder recorder, ToolProvider tools,
                                long toolLoopBudgetMs, ToolExecutor executor,
                                Supplier<String> systemPrompt, AgentExecutionRuntime agentRuntime,
                                boolean ownsAgentRuntime) {
        // 派生 callTimeout 10s，不改动调用方传入的 client
        this.client = client.newBuilder().callTimeout(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS).build();
        this.apiKey = apiKey;
        this.endpoint = endpoint;
        this.recorder = recorder;
        this.tools = tools == null ? DeepSeekLlmProvider::defaultTools : tools;
        this.toolLoopBudgetMs = Math.max(0, toolLoopBudgetMs);
        this.executor = executor;
        this.systemPrompt = systemPrompt;
        this.agentRuntime = java.util.Objects.requireNonNull(agentRuntime, "agentRuntime");
        this.ownsAgentRuntime = ownsAgentRuntime;
        this.executorService = new ThreadPoolExecutor(
                DEFAULT_WORKERS, DEFAULT_WORKERS, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(DEFAULT_QUEUE_CAPACITY),
                r -> {
                    Thread t = new Thread(r, "deepseek-llm-" + WORKER_SEQ.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public CompletableFuture<Reply> chat(String text, SessionContext ctx) {
        // 旧入口（无 utteranceId）：事件无从归属，交由 record(null, …) 丢弃，不产生幽灵 round
        return chat(text, ctx, null);
    }

    @Override
    public CompletableFuture<Reply> chat(String text, SessionContext ctx, String utteranceId) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("deepseek llm provider closed"));
        }
        CompletableFuture<Reply> result = new CompletableFuture<>();
        pending.add(result);
        if (closed.get()) {
            // D06c 竞争防护:登记瞬间恰逢 close 已排空——立即终态,不悬挂
            pending.remove(result);
            result.completeExceptionally(
                    new IllegalStateException("deepseek llm provider closed"));
            return result;
        }
        long submittedAt = System.nanoTime();
        long requestBudgetMs = toolLoopBudgetMs == Long.MAX_VALUE ? 45_000
                : toolLoopBudgetMs > 0 ? toolLoopBudgetMs : 10_000;
        AtomicReference<Call> activeCall = new AtomicReference<>();
        AtomicReference<Future<?>> workerRef = new AtomicReference<>();
        AtomicReference<Future<?>> deadlineRef = new AtomicReference<>();
        var deadlineExpired = new java.util.concurrent.atomic.AtomicBoolean();
        result.whenComplete((reply, error) -> {
            pending.remove(result);
            Future<?> deadline = deadlineRef.get();
            if (deadline != null) deadline.cancel(false);
            if (error != null) {
                Call call = activeCall.get();
                if (call != null) call.cancel();
                Future<?> worker = workerRef.get();
                if (worker != null) {
                    worker.cancel(true);
                    ((ThreadPoolExecutor) executorService).remove((Runnable) worker);
                }
            }
        });
        Runnable task = () -> {
            if (result.isDone() || deadlineExpired.get()) return;
            long start = System.nanoTime();
            phase(utteranceId, "queue", submittedAt, 0, "ok", "");
            try {
                Reply reply = callAndParse(text, ctx, activeCall, utteranceId, submittedAt, requestBudgetMs);
                if (result.isDone() || deadlineExpired.get()) return;
                boolean privateTurn = ToolCapability.Invocation.from(ctx) != null;
                recorder.record(utteranceId, TelemetryStages.LLM, "info",
                        Map.of("text", privateTurn ? "[redacted]" : text, "reply", privateTurn ? reply.kind() : replySummary(reply),
                                "durationMs", elapsedMs(start), "totalMs", elapsedMs(submittedAt)));
                result.complete(reply);
            } catch (IOException | RuntimeException e) {
                if (result.isDone() || deadlineExpired.get()) return;
                boolean privateTurn = ToolCapability.Invocation.from(ctx) != null;
                recorder.record(utteranceId, TelemetryStages.LLM, "error",
                        Map.of("text", privateTurn ? "[redacted]" : text, "error", privateTurn ? e.getClass().getSimpleName() : String.valueOf(e.getMessage()),
                                "durationMs", elapsedMs(start), "totalMs", elapsedMs(submittedAt)));
                result.completeExceptionally(e instanceof IOException
                        ? new RuntimeException("deepseek llm request failed", e) : e);
            }
        };
        try {
            Future<?> deadline = deadlines.schedule(() -> {
                if (result.isDone()) return;
                deadlineExpired.set(true);
                // Never execute user CompletableFuture callbacks on the shared timing thread.
                // Each timeout owns its completion thread; cancel work before publishing it.
                Thread.ofVirtual().name("deepseek-deadline-complete").start(() -> {
                    Call call = activeCall.get();
                    if (call != null) call.cancel();
                    Future<?> worker = workerRef.get();
                    if (worker != null) {
                        worker.cancel(true);
                        ((ThreadPoolExecutor) executorService).remove((Runnable) worker);
                    }
                    phase(utteranceId, "deadline", submittedAt, 0, "timeout", "");
                    result.completeExceptionally(new java.util.concurrent.TimeoutException("model request deadline exceeded"));
                });
            }, requestBudgetMs, TimeUnit.MILLISECONDS);
            deadlineRef.set(deadline);
            if (result.isDone()) deadline.cancel(false);
            Future<?> worker = ((ThreadPoolExecutor) executorService).submit(task);
            workerRef.set(worker);
            if (result.isDone()) {
                worker.cancel(true);
                ((ThreadPoolExecutor) executorService).remove((Runnable) worker);
            }
        } catch (RejectedExecutionException e) {
            result.completeExceptionally(new LlmException("deepseek llm executor overloaded", e));
        }
        return result;
    }

    private static long elapsedMs(long start) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0, System.nanoTime() - start));
    }

    /** Phase metrics deliberately exclude prompts, arguments, results, endpoints and error text. */
    private void phase(String id, String phase, long start, int round, String outcome, String tool) {
        // Only server-declared tool names are supplied by the caller, never arbitrary model text.
        try {
            recorder.record(id, "llm_phase", "info", Map.of("phase", phase,
                    "durationMs", elapsedMs(start), "round", round, "outcome", outcome, "tool", tool));
        } catch (RuntimeException ignored) { /* observability must not change navigation */ }
    }

    /** reply 摘要：action → intent 摘要（domain/intent），text → 截断 80 字符。 */
    private static String replySummary(Reply reply) {
        Intent intent = reply.intent();
        if (intent != null) {
            return "action:" + intent.domain() + "/" + intent.intent();
        }
        String t = reply.text() == null ? "" : reply.text();
        return "text:" + (t.length() <= 80 ? t : t.substring(0, 80));
    }

    /**
     * 多轮工具循环：最多 {@link #MAX_LLM_ROUNDS} 次 LLM 调用。模型与工具共享单调时钟预算，
     * 到期结束任务；预算内最后一轮强制直答。car_control 工具调用立即终局。
     */
    private Reply callAndParse(String text, SessionContext ctx, AtomicReference<Call> activeCall,
                              String utteranceId, long submittedAt, long requestBudgetMs) throws IOException {
        try (var request = tools.open(executor, systemPrompt, ToolCapability.Invocation.from(ctx))) {
            return callAndParse(text, ctx, activeCall, utteranceId, submittedAt, requestBudgetMs, request);
        }
    }

    private Reply callAndParse(String text, SessionContext ctx, AtomicReference<Call> activeCall,
                              String utteranceId, long submittedAt, long requestBudgetMs, ToolProvider.Request request)
            throws IOException {
        List<FunctionTool> compactTools = ToolSchemaCompactor.compact(request.tools());
        boolean hasResolver = compactTools.stream().anyMatch(t -> NavigationCandidateReplies.RESOLVE_TOOL.equals(t.name()));
        var invocation = ToolCapability.Invocation.from(ctx);
        List<FunctionTool> requestToolSnapshot = hasResolver || invocation != null
                ? compactTools.stream().filter(t -> !NAVIGATE_TOOL_NAME.equals(t.name())).toList() : compactTools;
        AtomicInteger currentRound = new AtomicInteger();
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(systemMessage(ctx, requestToolSnapshot, request.prompt()));
        com.autovoice.server.contracts.RequestMemory.appendMessages(ctx, (role, content) ->
                messages.add(MAPPER.createObjectNode().put("role", role).put("content", content)));
        messages.add(userMessage(text));
        RequestToolExecutor requestTools = new RequestToolExecutor(
                call -> {
                    if (NavigationRequestContext.requiresResolution(call.name(), requestToolSnapshot)) {
                        throw new LlmException("请先调用 resolve_navigation，根据本轮定位解析目的地");
                    }
                    long started = System.nanoTime();
                    String outcome = "error";
                    try {
                        NavigationTrace trace=navigationTrace(call.name(),call.argumentsJson(),utteranceId,text);
                        String arguments = invocation == null
                                ? NavigationRequestContext.bind(call.name(), call.argumentsJson(), ctx, text)
                                : invocation.arguments(call.name(), call.argumentsJson());
                        String value = runTool(request.executor(), call.id(), call.name(), arguments, trace);
                        outcome = "ok";
                        return value;
                    } finally {
                        String name = requestToolSnapshot.stream().anyMatch(t -> t.name().equals(call.name()))
                                ? call.name() : "undeclared";
                        phase(utteranceId, "tool", started, currentRound.get(), outcome, name);
                    }
                },
                (call, error) -> "工具执行失败：" + error.getMessage(),
                com.autovoice.server.agentloop.ToolExecutionPolicy.declared(requestToolSnapshot),
                agentRuntime);
        long remainingMs = requestBudgetMs - elapsedMs(submittedAt);
        if (remainingMs <= 0 || Thread.currentThread().isInterrupted()) throw new IOException("model request deadline exceeded");
        AgentLoop<JsonNode, Reply> loop = new AgentLoop<>(
                new AgentLoop.Policy(MAX_LLM_ROUNDS, toolLoopBudgetMs, true, remainingMs), requestTools,
                new AgentLoop.Adapter<>() {
                    @Override public void cancelExecution() {
                        Call call = activeCall.get();
                        if (call != null) call.cancel();
                    }
                    @Override
                    public JsonNode callModel(int round, boolean toolsAllowed) throws Exception {
                        List<FunctionTool> enabled = toolsAllowed ? requestToolSnapshot : List.of();
                        currentRound.set(round);
                        long started = System.nanoTime();
                        String outcome = "error";
                        try {
                            JsonNode message = callChat(messages, enabled, activeCall);
                            outcome = "ok";
                            return message;
                        } finally {
                            phase(utteranceId, "model", started, round, outcome, "");
                        }
                    }

                    @Override
                    public List<AgentToolCall> toolCalls(JsonNode message) {
                        return agentToolCalls(message.path("tool_calls"));
                    }

                    @Override
                    public java.util.Optional<Reply> terminal(JsonNode message, List<AgentToolCall> calls)
                            throws Exception {
                        JsonNode raw = message.path("tool_calls");
                        if (invocation != null && calls.stream().anyMatch(c -> NAVIGATE_TOOL_NAME.equals(c.name())))
                            return java.util.Optional.of(Reply.ofText("请在设备上确认目的地。"));
                        if (isTerminalTool(raw) && raw.size() != 1)
                            throw new LlmException("ambiguous: terminal tool must be the only call");
                        if (calls.stream().anyMatch(call -> NavigationRequestContext.requiresResolution(
                                call.name(), requestToolSnapshot))) return java.util.Optional.empty();
                        if (!isTerminalTool(raw)) return java.util.Optional.empty();
                        String name = raw.get(0).path("function").path("name").asText();
                        if (requestToolSnapshot.stream().noneMatch(t -> t.name().equals(name)))
                            throw new LlmException("unsupported: disabled terminal tool");
                        return java.util.Optional.of(terminalReply(raw, utteranceId));
                    }

                    @Override
                    public java.util.Optional<Reply> terminalAfterTools(JsonNode message, List<AgentToolResult> results) {
                        var direct = directToolReply(message, results);
                        if (direct.isPresent() || currentRound.get() != 1 || ctx == null
                                || !(ctx.attrs().get(com.autovoice.server.contracts.NewsSlot.KEY)
                                instanceof com.autovoice.server.contracts.NewsSlot slot)) return direct;
                        return prepareNews(slot, results, message, messages);
                    }

                    private java.util.Optional<Reply> directToolReply(
                            JsonNode message, List<AgentToolResult> results) {
                        return invocation == null ? NavigationCandidateReplies.from(results, requestToolSnapshot)
                                : invocation.terminal();
                    }

                    @Override
                    public void appendToolResults(JsonNode message, List<AgentToolResult> results) {
                        messages.add(assistantToolCallsMessage(message));
                        for (AgentToolResult result : results) {
                            messages.add(toolResultMessage(result.call().id(), result.content()));
                        }
                    }

                    @Override
                    public Reply finish(JsonNode message) {
                        return textReply(message);
                    }

                    @Override
                    public Reply exhausted(JsonNode lastMessage) {
                        throw new LlmException("deepseek llm tool loop ended without terminal result");
                    }
                }, agentRuntime);
        try {
            return loop.run().bindLlm(utteranceId);
        } catch (LlmException | IOException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("deepseek llm request cancelled", e);
        } catch (Exception e) {
            throw new IOException("deepseek agent loop failed", e);
        }
    }

    private java.util.Optional<Reply> prepareNews(com.autovoice.server.contracts.NewsSlot slot,
            List<AgentToolResult> results, JsonNode message, List<ObjectNode> history) {
        if (results.size() != 1) return java.util.Optional.empty();
        var result = results.get(0);
        if (result.error() || !"web_search".equals(result.call().name())) return java.util.Optional.empty();
        try {
            var data = MAPPER.readTree(result.content());
            var mode = data.path("mode").asText();
            if (!List.of("news","city","local","international").contains(mode)
                    || !mode.equals(MAPPER.readTree(result.call().argumentsJson()).path("mode").asText())
                    || (List.of("city","local").contains(mode) && data.path("city").asText().isBlank())
                    || !data.path("results").isArray() || data.path("results").isEmpty()) return java.util.Optional.empty();
            for (var item : data.path("results")) {
                for (String field : List.of("title","source","date","url"))
                    if (item.path(field).asText().isBlank()) return java.util.Optional.empty();
                java.time.OffsetDateTime.parse(item.path("date").asText());
                var uri = java.net.URI.create(item.path("url").asText());
                if (uri.getHost() == null || !List.of("https","http").contains(uri.getScheme()))
                    return java.util.Optional.empty();
            }
            var body = MAPPER.createObjectNode().put("model", MODEL).put("stream", true);
            body.putObject("thinking").put("type","disabled");
            var messages = body.putArray("messages");
            history.forEach(messages::add);
            messages.add(assistantToolCallsMessage(message));
            messages.add(toolResultMessage(result.call().id(), result.content()));
            Call call = client.newCall(new Request.Builder().url(endpoint)
                    .post(RequestBody.create(MAPPER.writeValueAsString(body), JSON_MEDIA_TYPE))
                    .header(HEADER_AUTHORIZATION, BEARER_PREFIX + apiKey).build());
            call.timeout().timeout(18, java.util.concurrent.TimeUnit.SECONDS);
            if (!slot.prepare(out -> NewsStreamGenerator.generate(call, out), call::cancel))
                return java.util.Optional.empty();
            return java.util.Optional.of(Reply.ofAction(Intent.of("1.0","news","read_briefing",
                    Map.of(),1.0,"llm.news","{}"), "正在整理新闻"));
        } catch (IOException | RuntimeException invalid) {
            return java.util.Optional.empty();
        }
    }

    private static List<AgentToolCall> agentToolCalls(JsonNode toolCalls) {
        if (!toolCalls.isArray()) return List.of();
        List<AgentToolCall> out = new ArrayList<>();
        for (JsonNode tc : toolCalls) {
            out.add(new AgentToolCall(tc.path("id").asText(""),
                    tc.path("function").path("name").asText(""),
                    tc.path("function").path("arguments").asText("{}")));
        }
        return out;
    }

    /** 一次 LLM 调用：组装 messages + tools（空则不设 tools 字段），返回 choices[0].message。 */
    private JsonNode callChat(List<ObjectNode> messages, List<FunctionTool> tools,
                              AtomicReference<Call> activeCall) throws IOException {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("model", MODEL);
        // Flash defaults to thinking; this voice tool loop uses ordinary assistant messages.
        root.putObject("thinking").put("type", "disabled");
        ArrayNode messagesArr = root.putArray("messages");
        messages.forEach(messagesArr::add);
        if (!tools.isEmpty()) {
            ArrayNode toolsArr = root.putArray("tools");
            for (FunctionTool tool : tools) {
                ObjectNode toolNode = toolsArr.addObject();
                toolNode.put("type", "function");
                ObjectNode fn = toolNode.putObject("function");
                fn.put("name", tool.name());
                fn.put("description", tool.description());
                fn.set("parameters", MAPPER.readTree(tool.parametersJson()));
            }
            root.put("parallel_tool_calls", true);
        }
        root.put("stream", false);
        Request request = new Request.Builder()
                .url(endpoint)
                .post(RequestBody.create(MAPPER.writeValueAsString(root), JSON_MEDIA_TYPE))
                .header(HEADER_AUTHORIZATION, BEARER_PREFIX + apiKey)
                .build();
        Call call = client.newCall(request);
        activeCall.set(call);
        if (Thread.currentThread().isInterrupted()) call.cancel();
        try (Response response = call.execute()) {
            String body = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) {
                throw new LlmException("deepseek llm returned HTTP " + response.code() + ": " + body);
            }
            JsonNode parsed = MAPPER.readTree(body);
            JsonNode choices = parsed.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                throw new LlmException("deepseek llm response has no choices: " + body);
            }
            return choices.get(0).path("message");
        } finally {
            activeCall.compareAndSet(call, null);
        }
    }

    /** 无工具调用 → content → text 回复；content 缺失视为 LLM 侧异常。 */
    private static Reply textReply(JsonNode message) {
        JsonNode content = message.path("content");
        if (content.isMissingNode() || content.isNull() || content.asText().isBlank()) {
            throw new LlmException("deepseek llm response message has no content or tool_calls: " + message);
        }
        return Reply.ofText(content.asText());
    }

    /** tool_calls 中任一 function.name 是终局工具（car_control / navigate / exit_dialogue）。 */
    private static boolean isTerminalTool(JsonNode toolCalls) {
        for (JsonNode tc : toolCalls) {
            String name = tc.path("function").path("name").asText("");
            if (TOOL_NAME.equals(name) || NAVIGATE_TOOL_NAME.equals(name)
                    || EXIT_DIALOGUE_TOOL_NAME.equals(name) || PLAN_TRAVEL_TOOL_NAME.equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static Reply semanticText(String turnId, String kind, String text) {
        if (turnId == null || turnId.isBlank()) return Reply.ofText(text);
        return SemanticCandidate.llm(turnId, new SemanticCandidate.Text(kind, text)).reply(turnId, text);
    }

    private static Reply terminalReply(JsonNode toolCalls, String turnId) throws IOException {
        for (JsonNode tc : toolCalls) {
            String name = tc.path("function").path("name").asText("");
            String arguments = tc.path("function").path("arguments").asText("");
            if (TOOL_NAME.equals(name)) {
                return carControlReply(arguments, turnId);
            }
            if (NAVIGATE_TOOL_NAME.equals(name)) {
                return navigateReply(arguments);
            }
            if (EXIT_DIALOGUE_TOOL_NAME.equals(name)) {
                JsonNode args = VehicleAgentTools.arguments(arguments);
                if (!args.isObject() || !args.isEmpty()) throw new LlmException("invalid exit_dialogue arguments");
                Intent intent = Intent.of("1.0", "conversation", "exit_dialogue", Map.of(), 1.0,
                        "llm.exit-dialogue", arguments);
                return Reply.ofAction(intent, "好的，已退出当前对话");
            }
            if (PLAN_TRAVEL_TOOL_NAME.equals(name)) {
                JsonNode args = MAPPER.readTree(arguments);
                String city = args.path("city").asText("").strip();
                int days = args.path("days").asInt(1);
                if (city.isBlank() || city.length() > 30 || days < 1 || days > 3) {
                    throw new LlmException("invalid plan_travel arguments");
                }
                Intent intent = Intent.of("1.0", "travel", "plan_guide",
                        Map.of("city", SlotValue.stringValue(city), "days", SlotValue.number(days)),
                        1.0, "llm.plan_travel", arguments);
                return Reply.ofAction(intent, "正在生成" + city + days + "日游攻略");
            }
        }
        throw new LlmException("deepseek llm called unexpected tool: "
                + toolCalls.path(0).path("function").path("name").asText(""));
    }

    private static Reply carControlReply(String arguments, String turnId) throws IOException {
        JsonNode args = VehicleAgentTools.arguments(arguments);
        String domain = args.path("domain").asText("");
        String action = args.path("action").asText("");
        if (domain.isBlank() || action.isBlank()) {
            throw new LlmException("deepseek llm car_control missing domain/action: " + arguments);
        }
        if ("climate".equals(domain)) return semanticText(turnId, "clarify", "请再说一次需要的空调设置");
        if (!VehicleAgentTools.validWindowCommand(args)) throw new LlmException("unsupported car_control arguments");
        Intent intent = Intent.of("1.0", domain, action, Map.of(), 1.0, INTENT_SOURCE, arguments);
        return Reply.ofAction(intent, SpeakTexts.speak(intent));
    }

    /** 解析 navigate arguments（poiname/lat/lon + 可选 waypoints）→ navigation/navigate action 回复（spec §4.2）。 */
    private static Reply navigateReply(String arguments) throws IOException {
        JsonNode args = MAPPER.readTree(arguments);
        String poiname = args.path("poiname").asText("");
        JsonNode lat = args.path("lat");
        JsonNode lon = args.path("lon");
        if (poiname.isBlank() || !lat.isNumber() || !lon.isNumber()) {
            throw new LlmException("deepseek llm navigate missing poiname/lat/lon: " + arguments);
        }
        Map<String, SlotValue> slots = new LinkedHashMap<>();
        slots.put(SLOT_POINAME, SlotValue.stringValue(poiname));
        slots.put(SLOT_LAT, SlotValue.number(lat.asDouble()));
        slots.put(SLOT_LON, SlotValue.number(lon.asDouble()));
        JsonNode waypoints = args.path(SLOT_WAYPOINTS);
        if (waypoints.isArray() && !waypoints.isEmpty()) {
            // 多目的地（先去A再去B）：逐项校验途经点 poiname/lat/lon 齐备后，整体序列化为
            // JSON 文本走 string 槽——SlotValue 无数组类型，端侧 parseSlots 对数组 value
            // 直接丢弃整个 reply（硬约束），string 槽全链路无损，端侧自行解析。
            for (JsonNode wp : waypoints) {
                if (wp.path("poiname").asText("").isBlank()
                        || !wp.path("lat").isNumber() || !wp.path("lon").isNumber()) {
                    throw new LlmException("deepseek llm navigate waypoint missing poiname/lat/lon: " + wp);
                }
            }
            slots.put(SLOT_WAYPOINTS, SlotValue.stringValue(MAPPER.writeValueAsString(waypoints)));
        }
        Intent intent = Intent.of("1.0", "navigation", "navigate", slots, 1.0,
                NAVIGATE_INTENT_SOURCE, arguments);
        return Reply.ofAction(intent, SpeakTexts.speak(intent));
    }

    /**
     * 保留失败类型，由 RequestToolExecutor 转成错误 tool_result；失败不可伪装为成功缓存。
     */
    private NavigationTrace navigationTrace(String name,String arguments,String utteranceId,String input) {
        String actual=arguments;
        if (!NavigationCandidateReplies.RESOLVE_TOOL.equals(name)) {
            if (!"mcp_tools_execute".equals(name)) return NavigationTrace.NONE;
            try {
                JsonNode wrapper=MAPPER.readTree(arguments);
                if (!NavigationCandidateReplies.RESOLVE_TOOL.equals(wrapper.path("name").asText())) return NavigationTrace.NONE;
                actual=wrapper.path("arguments").toString();
            } catch (java.io.IOException ignored) { return NavigationTrace.NONE; }
        }
        NavigationTrace trace=NavigationTrace.create(recorder,utteranceId,input);
        trace.arguments("model",actual);
        return trace;
    }

    private String runTool(ToolExecutor executor, String callId, String name, String argumentsJson,NavigationTrace trace) {
        if (Thread.currentThread().isInterrupted()) {
            throw new LlmException("tool call cancelled before execution: " + name);
        }
        if (executor == null) {
            throw new LlmException("工具执行不可用");
        }
        return executor.executeCall(callId, name, argumentsJson, trace);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        // D06b:排队/在途请求确定性终态——等待方不因队列被丢弃而挂起
        for (CompletableFuture<Reply> future : pending) {
            future.completeExceptionally(
                    new IllegalStateException("deepseek llm provider closed"));
        }
        pending.clear();
        deadlines.shutdownNow();
        executorService.shutdownNow();
        if (ownsAgentRuntime) agentRuntime.close();
    }

    /** system 消息（OpenAI 兼容）；prompt 未配置（null/空白）回退内置默认。 */
    private ObjectNode systemMessage(SessionContext ctx, List<FunctionTool> enabledTools, String prompt) {
        if (prompt == null || prompt.isBlank()) {
            prompt = DEFAULT_SYSTEM_PROMPT;
        }
        if (enabledTools.stream().anyMatch(t -> EXIT_DIALOGUE_TOOL_NAME.equals(t.name()))) {
            prompt += DIALOGUE_CONTROL_POLICY;
        }
        if (enabledTools.stream().anyMatch(t -> PLAN_TRAVEL_TOOL_NAME.equals(t.name()))) {
            prompt += "\n用户询问城市有什么好玩的、景点推荐、一日游或多日游攻略时，必须调用 plan_travel 识别城市和天数。"
                    + "泛问有什么好玩的按一天处理。不要把行程攻略请求识别成导航；不要在这一步写攻略。";
        }
        boolean hasResolver = enabledTools.stream()
                .anyMatch(t -> "resolve_navigation".equals(t.name()));
        if (hasResolver) {
            prompt += "\n单目的地导航必须先调用 resolve_navigation 展示候选；本轮不要自行选择候选，"
                    + "也不要直接调用 navigate。用户下一轮明确说序号或名称后才开始导航。"
                    + "多地点导航把所有地点按口述顺序放进一次 resolve_navigation；系统会为每站"
                    + "保留候选并创建草稿，等待用户确认。"
                    + "多条件找地点时，把明确的品牌、类别、具体别名、描述性特征和当前营业要求写进逐站 constraints。"
                    + "先区分目的地、到访目的和地点筛选条件：去明确地点买杯咖啡、喝咖啡、吃饭、接人、送人、逛逛或购物，"
                    + "后半句是到访目的，不能据此给该地点添加 category、feature、brand 或 alias，也不能额外增加一站。"
                    + "例如‘去人民广场买杯咖啡’只查人民广场，constraints 留空，不承诺那里有咖啡；"
                    + "‘先去人民广场喝咖啡，再去火车站接人’只保留这两个明确地点及顺序。"
                    + "只有明确要求找某地附近的咖啡店，才以该地为 reference、咖啡店为搜索目标。"
                    + "明确提出的品牌、当前营业、有摩天轮等真正筛选条件仍须保留，不能当作到访目的忽略。"
                    + "沿途兼容快充、到达保留电量、充电并休息用 chargingPlan。单纯找附近充电站用普通地点查询。"
                    + "工具提示条件未知或缺少规划数据时，按工具结果说明。"
                    + "用户要求预览路线、比较路线、问去某地要多久或多远、或给出路线偏好时，"
                    + "调用 resolve_navigation 并填写 routePreviewPreference，无明确偏好填 DEFAULT，等待用户选择目的地。"
                    + "这些请求禁止调用 navigate。";
        }
        prompt += com.autovoice.server.contracts.RequestLocation.planningPolicy(ctx);
        String nearbyLocation = com.autovoice.server.contracts.RequestLocation.nearbyLocation(ctx);
        if (nearbyLocation != null) {
            prompt += "\n车辆坐标(lon,lat,GCJ02)=" + nearbyLocation + "。";
            if (hasResolver) {
                prompt += "调用 resolve_navigation 时传 location；候选取附近优先。多站保持口述顺序。";
            } else {
                prompt += "地点候选取附近优先；多站保持口述顺序。";
            }
        }
        if (hasResolver && ctx != null && ctx.language() != null &&
                (ctx.language().equalsIgnoreCase("zh") || ctx.language().toLowerCase(java.util.Locale.ROOT).startsWith("zh-"))) {
            prompt += "\n本会话语言为中文。澄清、拒绝、错误提示和普通回复均使用简体中文，"
                    + "包括没有定位或需要询问城市时；不要切换成英文。";
        }
        if (Reply.supportsMarkdown(ctx)) {
            prompt += "\n最终文本回复用 Markdown，短答直接写自然段。长答用二级标题、短段落和加粗重点，"
                    + "不用表格、HTML、图片、代码围栏或裸网址。新闻以二级标题点明范围，"
                    + "每条用加粗小标题、简短正文和独立一行的来源及日期，条目之间空一行。"
                    + "保持口语简短，不改变工具调用和操作参数格式。";
        }
        ObjectNode m = MAPPER.createObjectNode();
        m.put("role", "system");
        m.put("content", prompt);
        return m;
    }

    /** user 消息（OpenAI 兼容）。 */
    private static ObjectNode userMessage(String text) {
        ObjectNode m = MAPPER.createObjectNode();
        m.put("role", "user");
        m.put("content", text);
        return m;
    }

    /** assistant 工具调用消息：同一轮调用整体回传，保持 OpenAI tool batch 语义。 */
    private static ObjectNode assistantToolCallsMessage(JsonNode message) {
        ObjectNode m = MAPPER.createObjectNode();
        m.put("role", "assistant");
        if (message.path("content").isTextual()) m.put("content", message.path("content").asText());
        m.set("tool_calls", message.path("tool_calls").deepCopy());
        return m;
    }

    /** tool 结果消息：工具执行结果文本回 LLM 续轮。 */
    private static ObjectNode toolResultMessage(String toolCallId, String content) {
        ObjectNode m = MAPPER.createObjectNode();
        m.put("role", "tool");
        m.put("tool_call_id", toolCallId);
        m.put("content", content);
        return m;
    }
}
