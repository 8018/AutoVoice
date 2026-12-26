package com.autovoice.server.llm;

import com.autovoice.server.businesscatalog.SemanticPolicy;
import com.autovoice.server.businesscatalog.TurnMessages;

import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.businesscatalog.NewsSlot;
import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.cost.CostTicket;
import com.autovoice.server.safety.ContentSafety;

import com.autovoice.server.agentloop.AgentLoop;
import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.agentloop.AgentToolCall;
import com.autovoice.server.agentloop.AgentToolResult;
import com.autovoice.server.agentloop.ModelToolPolicy;
import com.autovoice.server.agentloop.RequestToolExecutor;
import com.autovoice.server.agentloop.ToolSchemaCompactor;
import com.autovoice.server.contracts.FunctionTool;
import com.autovoice.server.contracts.ToolCallTrace;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.LlmProvider;
import com.autovoice.server.contracts.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.businesscatalog.context.TaskContext;
import com.autovoice.server.contracts.SlotValue;
import com.autovoice.server.businesscatalog.SpeakTexts;
import com.autovoice.server.contracts.ToolExecutor;
import com.autovoice.server.contracts.ToolExecutor.ToolProvider;
import com.autovoice.server.contracts.FunctionTool.ToolCapability;
import com.autovoice.server.businesscatalog.VehicleAgentTools;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.contracts.telemetry.TelemetryStages;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.Call;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.IOException;
import java.util.ArrayList;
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
 * <p>Only local failure categories and numeric HTTP status cross the model future.
 * Cancellation and content safety keep their separate control flow.</p>
 */
public final class DeepSeekLlmProvider implements LlmProvider, AutoCloseable {

    /** DeepSeek OpenAI 兼容端点默认地址。 */
    public static final String DEFAULT_ENDPOINT = "https://api.deepseek.com/chat/completions";

    /** 模型/工具循环预算（毫秒）：超时停止追加调用并取消当前模型请求。
     * 预算为慢 MCP 和降级链路留余量。 */
    public static final long DEFAULT_TOOL_LOOP_BUDGET_MS = 20_000;

    /** 单次 chat 的最大 LLM 调用轮数（最后 1 轮不带 tools 强制直答）。
     * 7 轮兼容多工具与失败恢复。 */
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

    // Limit negation to a window action in the same clause. Never invert a
    // negative instruction into an instruction to perform the opposite action.
    private static final String WINDOW_NEGATION = "(?:(?<!分)别|不要|不用|不许|禁止|无需|不能|勿)";
    private static final String WINDOW_ACTION = "(?:打开|[开关升降摇拉合])";
    private static final String WINDOW_NOUN = "窗(?:户|子|玻璃)?";
    private static final java.util.regex.Pattern NEGATED_WINDOW = java.util.regex.Pattern.compile(
            WINDOW_NEGATION + "(?:再|去|帮我|给我|自动|把|将|请|先){0,5}"
                    + "(?:" + WINDOW_ACTION + "[^，。！？、,;；!?]{0,8}窗"
                    + "|[^，。！？、,;；!?]{0,6}" + WINDOW_NOUN + WINDOW_ACTION + ")"
                    + "|" + WINDOW_NOUN + WINDOW_NEGATION + "(?:再|自动|去){0,3}" + WINDOW_ACTION);

    /** 退出当前普通语音对话；由客户端会话状态机执行，不关闭应用。 */
    static final String EXIT_DIALOGUE_TOOL_NAME = VehicleAgentTools.EXIT_DIALOGUE;
    static final String PLAN_TRAVEL_TOOL_NAME = VehicleAgentTools.PLAN_TRAVEL;

    /** intent.source 值：LLM 工具调用产出的意图。 */
    static final String INTENT_SOURCE = "llm.car_control";

    /** 槽位名（与端侧 RuleNluProvider / shared contracts 对齐）。 */
    static final String SLOT_TEMPERATURE = SpeakTexts.SLOT_TEMPERATURE;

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
    private final String model;
    /** 链路事件记录器（Task 4 插桩：llm；telemetry 禁用时是 Noop）。 */
    private final TelemetryRecorder recorder;
    /** 注入 LLM 的启用工具（car_control + MCP 工具合并；Task 9 起）。 */
    private final ToolProvider tools;
    private final ModelToolPolicy policy;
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
    private final AtomicBoolean closed = new AtomicBoolean();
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
        this(ModelToolPolicy.NONE, client, apiKey, endpoint, recorder, DeepSeekLlmProvider::defaultTools,
                DEFAULT_TOOL_LOOP_BUDGET_MS, null, null, new AgentExecutionRuntime(), true, MODEL);
    }

    public DeepSeekLlmProvider(ModelToolPolicy policy, OkHttpClient client, String apiKey, String endpoint,
                               TelemetryRecorder recorder) {
        this(policy, client, apiKey, endpoint, recorder, DeepSeekLlmProvider::defaultTools,
                DEFAULT_TOOL_LOOP_BUDGET_MS, null, null, new AgentExecutionRuntime(), true, MODEL);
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
        this(ModelToolPolicy.NONE, client, apiKey, endpoint, recorder, tools, toolLoopBudgetMs, executor, systemPrompt,
                new AgentExecutionRuntime(), true, MODEL);
    }

    public DeepSeekLlmProvider(ModelToolPolicy policy, OkHttpClient client, String apiKey, String endpoint, TelemetryRecorder recorder,
                               ToolProvider tools, long toolLoopBudgetMs, ToolExecutor executor,
                               Supplier<String> systemPrompt) {
        this(policy, client, apiKey, endpoint, recorder, tools, toolLoopBudgetMs, executor, systemPrompt,
                new AgentExecutionRuntime(), true, MODEL);
    }

    /** Application assembly path: the injected runtime is process-owned and shared across providers. */
    public DeepSeekLlmProvider(OkHttpClient client, String apiKey, String endpoint, TelemetryRecorder recorder,
                               ToolProvider tools, long toolLoopBudgetMs, ToolExecutor executor,
                               Supplier<String> systemPrompt, AgentExecutionRuntime agentRuntime) {
        this(ModelToolPolicy.NONE, client, apiKey, endpoint, recorder, tools, toolLoopBudgetMs, executor, systemPrompt,
                agentRuntime, false, MODEL);
    }

    public DeepSeekLlmProvider(ModelToolPolicy policy, OkHttpClient client, String apiKey, String endpoint, TelemetryRecorder recorder,
                               ToolProvider tools, long toolLoopBudgetMs, ToolExecutor executor,
                               Supplier<String> systemPrompt, AgentExecutionRuntime agentRuntime) {
        this(policy, client, apiKey, endpoint, recorder, tools, toolLoopBudgetMs, executor, systemPrompt,
                agentRuntime, false, MODEL);
    }

    DeepSeekLlmProvider(OkHttpClient client, String apiKey, String endpoint,
                        TelemetryRecorder recorder, ToolProvider tools, long toolLoopBudgetMs, ToolExecutor executor,
                        Supplier<String> systemPrompt, AgentExecutionRuntime agentRuntime, boolean ownsAgentRuntime, String model) {
        this(ModelToolPolicy.NONE, client, apiKey, endpoint, recorder, tools, toolLoopBudgetMs, executor, systemPrompt, agentRuntime, ownsAgentRuntime, model);
    }

    private DeepSeekLlmProvider(ModelToolPolicy policy, OkHttpClient client, String apiKey, String endpoint,
                                TelemetryRecorder recorder, ToolProvider tools,
                                long toolLoopBudgetMs, ToolExecutor executor,
                                Supplier<String> systemPrompt, AgentExecutionRuntime agentRuntime,
                                boolean ownsAgentRuntime, String model) {
        this.model = model;
        // 派生 callTimeout 10s，不改动调用方传入的 client
        this.client = client.newBuilder()
                .retryOnConnectionFailure(false).followRedirects(false)
                .addNetworkInterceptor(chain -> {
                    // Retry-After: 0 on a 503 otherwise replays a prepaid POST within execute().
                    var sent = chain.call().request().tag(AtomicBoolean.class);
                    if (sent == null || sent.getAndSet(true)) throw new java.io.IOException("paid replay blocked");
                    return chain.proceed(chain.request());
                })
                .callTimeout(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS).build();
        this.apiKey = apiKey;
        this.endpoint = endpoint;
        this.recorder = recorder;
        this.policy = java.util.Objects.requireNonNull(policy);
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
        return chat(text, ctx, utteranceId, StageGate.OPEN);
    }

    @Override
    public CompletableFuture<Reply> chat(String text, SessionContext ctx, String utteranceId, StageGate gate) {
        if (!gate.tryStart()) return com.autovoice.server.contracts.OperationSink.revoked();
        SessionContext safeContext = ContentSafety.cleanMemory(ctx);
        if (ContentSafety.blockedInput(text, safeContext))
            return CompletableFuture.completedFuture(Reply.ofText(ContentSafety.REFUSAL));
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
        var recorder = gate.scopeRecorder(this.recorder);
        long submittedAt = System.nanoTime();
        long requestBudgetMs = toolLoopBudgetMs == Long.MAX_VALUE ? 45_000
                : toolLoopBudgetMs > 0 ? toolLoopBudgetMs : 10_000;
        AtomicReference<Call> activeCall = new AtomicReference<>();
        AtomicReference<Future<?>> workerRef = new AtomicReference<>();
        AtomicReference<Future<?>> deadlineRef = new AtomicReference<>();
        var deadlineExpired = new AtomicBoolean();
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
            phase(recorder, utteranceId, "queue", submittedAt, 0, "ok");
            try {
                gate.start();
                Reply reply = callAndParse(text, safeContext, activeCall, utteranceId, submittedAt, requestBudgetMs, gate, recorder);
                if (result.isDone() || deadlineExpired.get()) return;
                var fields = new java.util.LinkedHashMap<String, Object>();
                fields.put("kind", reply.kind());
                fields.put("durationMs", elapsedMs(start));
                fields.put("totalMs", elapsedMs(submittedAt));
                if (recorder.capturesTranscripts()) {
                    String answer = reply.speakText() != null && !reply.speakText().isBlank()
                            ? reply.speakText() : reply.text();
                    if (answer != null && !answer.isBlank()) {
                        fields.put("llmText", answer);
                    }
                }
                recordResult(recorder, utteranceId, "info", Map.copyOf(fields));
                result.complete(reply);
            } catch (IOException | RuntimeException e) {
                if (result.isDone() || deadlineExpired.get()) return;
                if (com.autovoice.server.contracts.ContentSafetyPolicy.Blocked.causedBy(e)) {
                    result.complete(Reply.ofText(ContentSafety.REFUSAL));
                    return;
                }
                if (StageGate.Revoked.find(e) != null) {
                    result.completeExceptionally(new StageGate.Revoked());
                    return;
                }
                if (e instanceof java.util.concurrent.CancellationException) {
                    result.cancel(false);
                    return;
                }
                var failure = sanitized(e);
                recordResult(recorder, utteranceId, "error",
                        Map.of("provider", "deepseek", "category", failure.code.name().toLowerCase(java.util.Locale.ROOT),
                                "status", failure.status, "durationMs", elapsedMs(start), "totalMs", elapsedMs(submittedAt)));
                // Evaluation and arbitration classify timeouts by type. Never forward the original throwable.
                if (e instanceof java.net.SocketTimeoutException) {
                    result.completeExceptionally(new java.net.SocketTimeoutException("deepseek timeout"));
                } else if (failure.code == Failure.TIMEOUT) {
                    result.completeExceptionally(new java.util.concurrent.TimeoutException("deepseek timeout"));
                } else {
                    result.completeExceptionally(failure);
                }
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
                    phase(recorder, utteranceId, "deadline", submittedAt, 0, "timeout");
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
            result.completeExceptionally(new LlmException("deepseek llm executor overloaded"));
        }
        return result;
    }

    enum Failure {
        HTTP, INVALID_JSON, MISSING_CHOICES, MISSING_CONTENT, PROVIDER_ERROR,
        AMBIGUOUS, UNSUPPORTED, INVALID_TOOL, TOOL_LIMIT, TRANSPORT, TIMEOUT, INTERNAL
    }

    /** Only these local codes and numeric statuses may cross the asynchronous boundary. */
    static final class ModelFailure extends LlmException {
        private final Failure code;
        private final int status;

        ModelFailure(Failure code) { this(code, 0); }

        ModelFailure(Failure code, int status) {
            super("deepseek " + code.name().toLowerCase(java.util.Locale.ROOT)
                    + (status == 0 ? "" : " HTTP " + status));
            this.code = code;
            this.status = status;
        }
    }

    private static ModelFailure sanitized(Exception error) {
        // Rebuild even our own failures: close() can attach untrusted suppressed exceptions.
        if (error instanceof ModelFailure failure) return new ModelFailure(failure.code, failure.status);
        if (error instanceof com.fasterxml.jackson.core.JsonProcessingException)
            return new ModelFailure(Failure.INVALID_JSON);
        if (error instanceof java.io.InterruptedIOException) return new ModelFailure(Failure.TIMEOUT);
        if (error instanceof IOException) return new ModelFailure(Failure.TRANSPORT);
        return new ModelFailure(Failure.INTERNAL);
    }

    private static void recordResult(TelemetryRecorder recorder, String id, String level, Map<String,Object> fields) {
        try {
            recorder.record(id, TelemetryStages.LLM, level, fields);
        } catch (RuntimeException ignored) { /* a broken recorder must not strand the model future */ }
    }

    private static long elapsedMs(long start) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0, System.nanoTime() - start));
    }

    /** Opt-in for local evaluation only. Ordinary telemetry never receives tool names. */
    @FunctionalInterface
    public interface EvaluationTimings extends TelemetryRecorder {}

    /** Phase metrics deliberately exclude prompts, arguments, results, endpoints and error text. */
    private static void phase(TelemetryRecorder recorder, String id, String phase, long start, int round, String outcome) {
        phase(recorder, id, phase, start, round, outcome, null);
    }

    private static void phase(TelemetryRecorder recorder, String id, String phase, long start,
                              int round, String outcome, String declaredTool) {
        try {
            var fields = new java.util.HashMap<String,Object>();
            fields.put("phase", phase);
            fields.put("durationMs", elapsedMs(start));
            fields.put("round", round);
            fields.put("outcome", outcome);
            if (declaredTool != null) fields.put("tool", declaredTool);
            recorder.record(id, "llm_phase", "info", Map.copyOf(fields));
        } catch (RuntimeException ignored) { /* observability must not change navigation */ }
    }

    /**
     * 多轮工具循环：最多 {@link #MAX_LLM_ROUNDS} 次 LLM 调用。模型与工具共享单调时钟预算，
     * 到期结束任务；预算内最后一轮强制直答。car_control 工具调用立即终局。
     */
    private Reply callAndParse(String text, SessionContext ctx, AtomicReference<Call> activeCall,
                              String utteranceId, long submittedAt, long requestBudgetMs, StageGate gate, TelemetryRecorder recorder) throws IOException {
        try (var request = tools.open(executor, systemPrompt, ToolCapability.Invocation.from(ctx), text, ctx)) {
            return callAndParse(text, ctx, activeCall, utteranceId, submittedAt, requestBudgetMs, request, gate, recorder);
        }
    }

    private Reply callAndParse(String text, SessionContext ctx, AtomicReference<Call> activeCall,
                              String utteranceId, long submittedAt, long requestBudgetMs, ToolProvider.Request request, StageGate gate,
                              TelemetryRecorder recorder)
            throws IOException {
        List<FunctionTool> compactTools = ToolSchemaCompactor.compact(request.tools());
        var invocation = ToolCapability.Invocation.from(ctx);
        boolean negatedWindow = NEGATED_WINDOW.matcher(text.replaceAll("\\s+", "")).find();
        List<FunctionTool> requestToolSnapshot = policy.visible(compactTools, ctx).stream()
                .filter(tool -> !negatedWindow || !TOOL_NAME.equals(tool.name()))
                .toList();
        AtomicInteger currentRound = new AtomicInteger();
        List<ObjectNode> messages = new ArrayList<>();
        ObjectNode system = systemMessage(ctx, requestToolSnapshot, request.prompt());
        if (negatedWindow) {
            system.put("content", system.path("content").asText()
                    + "\n用户否定了车窗操作。保持车窗现状，不调用车控，不推断当前开关状态或声称执行了操作。");
        }
        messages.add(system);
        TurnMessages.appendMessages(ctx, text, (role, content) ->
                messages.add(MAPPER.createObjectNode().put("role", role).put("content", content)));
        TaskContext.appendMessages(ctx, (role, content) ->
                messages.add(MAPPER.createObjectNode().put("role", role).put("content", content)));
        messages.add(userMessage(text));
        RequestToolExecutor requestTools = new RequestToolExecutor(
                call -> {
                    policy.rejection(call.name(), requestToolSnapshot).ifPresent(reason -> {
                        throw new ModelFailure(Failure.UNSUPPORTED);
                    });
                    long started = System.nanoTime();
                    String outcome = "error";
                    try {
                        var trace = policy.trace(call,recorder,utteranceId,text);
                        String arguments = invocation == null
                                ? policy.bind(call,ctx,text)
                                : invocation.arguments(call.name(), call.argumentsJson());
                        ContentSafety.requireAllowed("bound-arguments", arguments);
                        gate.start();
                        String value = runTool(request.executor(), call.id(), call.name(), arguments,
                                new ToolCallTrace.Scoped(trace, gate));
                        ContentSafety.requireAllowed("tool-result", value);
                        outcome = "ok";
                        return value;
                    } finally {
                        String declared = null;
                        if (recorder instanceof EvaluationTimings && "ok".equals(outcome)) {
                            declared = requestToolSnapshot.stream().map(FunctionTool::name)
                                    .filter(name -> name != null && name.equals(call.name())).findFirst().orElse(null);
                        }
                        phase(recorder, utteranceId, "tool", started, currentRound.get(), outcome, declared);
                    }
                },
                (call, error) -> {
                    ContentSafety.requireAllowed("tool-error", error.getMessage());
                    return "工具执行失败，服务不可用";
                },
                com.autovoice.server.agentloop.ToolExecutionPolicy.declared(requestToolSnapshot),
                agentRuntime);
        long remainingMs = requestBudgetMs - elapsedMs(submittedAt);
        if (remainingMs <= 0 || Thread.currentThread().isInterrupted()) throw new ModelFailure(Failure.TIMEOUT);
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
                            JsonNode message = callChat(messages, enabled, activeCall, request.temperature(), gate);
                            outcome = "ok";
                            return message;
                        } finally {
                            phase(recorder, utteranceId, "model", started, round, outcome);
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
                        if (invocation != null && calls.stream().anyMatch(c -> policy.ownsTerminal(c.name())))
                            return java.util.Optional.of(Reply.ofText("没有可确认的候选地点，请重新说出目的地。"));
                        if (isTerminalTool(raw) && raw.size() != 1)
                            throw new ModelFailure(Failure.AMBIGUOUS);
                        if (calls.stream().anyMatch(call -> policy.rejection(call.name(), requestToolSnapshot)
                                .isPresent())) return java.util.Optional.empty();
                        if (!isTerminalTool(raw)) return java.util.Optional.empty();
                        String name = raw.get(0).path("function").path("name").asText();
                        if (requestToolSnapshot.stream().noneMatch(t -> t.name().equals(name)))
                            throw new ModelFailure(Failure.UNSUPPORTED);
                        return java.util.Optional.of(terminalReply(raw, utteranceId));
                    }

                    @Override
                    public java.util.Optional<Reply> terminalAfterTools(JsonNode message, List<AgentToolResult> results) {
                        var direct = directToolReply(message, results);
                        if (direct.isPresent() || currentRound.get() != 1 || ctx == null
                                || !(ctx.attrs().get(com.autovoice.server.businesscatalog.NewsSlot.KEY)
                                instanceof com.autovoice.server.businesscatalog.NewsSlot slot)) return direct;
                        return prepareNews(slot, results, message, messages, gate.isMetered());
                    }

                    private java.util.Optional<Reply> directToolReply(
                            JsonNode message, List<AgentToolResult> results) {
                        return invocation == null ? policy.afterTools(results,requestToolSnapshot)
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
                        throw new ModelFailure(Failure.TOOL_LIMIT);
                    }
                }, agentRuntime, gate);
        try {
            return SemanticPolicy.bindLlm(loop.run(), utteranceId);
        } catch (java.util.concurrent.CancellationException | LlmException | IOException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.util.concurrent.CancellationException();
        } catch (Exception e) {
            StageGate.Revoked.rethrow(e);
            if (com.autovoice.server.contracts.ContentSafetyPolicy.Blocked.causedBy(e))
                throw new com.autovoice.server.contracts.ContentSafetyPolicy.Blocked();
            throw new ModelFailure(e instanceof java.util.concurrent.TimeoutException ? Failure.TIMEOUT : Failure.INTERNAL);
        }
    }

    private java.util.Optional<Reply> prepareNews(com.autovoice.server.businesscatalog.NewsSlot slot,
            List<AgentToolResult> results, JsonNode message, List<ObjectNode> history, boolean metered) {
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
            var encoded = metered ? DeepSeekPricing.encode(body) : MAPPER.writeValueAsBytes(body);
            Call call = client.newCall(new Request.Builder().tag(AtomicBoolean.class, new AtomicBoolean()).url(endpoint)
                    .post(RequestBody.create(encoded, JSON_MEDIA_TYPE))
                    .header(HEADER_AUTHORIZATION, BEARER_PREFIX + apiKey).build());
            call.timeout().timeout(18, java.util.concurrent.TimeUnit.SECONDS);
            int bytes = encoded.length;
            NewsSlot.Generation generation = new NewsSlot.Generation() {
                @Override public CostLedger.Quote quote() {
                    return metered ? DeepSeekPricing.quote(CostLedger.Service.NEWS, bytes)
                            : NewsSlot.Generation.super.quote();
                }
                @Override public void run(java.util.function.Consumer<String> out) throws IOException {
                    NewsStreamGenerator.generate(call, out);
                }
                @Override public void run(java.util.function.Consumer<String> out, CostTicket ticket) throws IOException {
                    NewsStreamGenerator.generate(call, out, ticket);
                }
            };
            if (!slot.prepare(generation, call::cancel))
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
                              AtomicReference<Call> activeCall, Double temperature, StageGate gate) throws IOException {
        ObjectNode root = DeepSeekMessageSupport.buildChatRequestBody(model, temperature, messages, tools);
        byte[] encoded = gate.isMetered() ? DeepSeekPricing.encode(root) : MAPPER.writeValueAsBytes(root);
        Request request = new Request.Builder().tag(AtomicBoolean.class, new AtomicBoolean())
                .url(endpoint)
                .post(RequestBody.create(encoded, JSON_MEDIA_TYPE))
                .header(HEADER_AUTHORIZATION, BEARER_PREFIX + apiKey)
                .build();
        Call call = client.newCall(request);
        if (!gate.isMetered() && !gate.tryPaidStart()) throw new StageGate.Revoked();
        var ticket = !gate.isMetered() ? com.autovoice.server.contracts.cost.CostTicket.FREE
                : gate.reserve(DeepSeekPricing.quote(encoded.length));
        activeCall.set(call);
        if (Thread.currentThread().isInterrupted()) call.cancel();
        try (Response response = call.execute()) {
            if (!response.isSuccessful()) throw new ModelFailure(Failure.HTTP, response.code());
            String body = response.body() == null ? "" : response.body().string();
            JsonNode parsed = DeepSeekMessageSupport.parseAndValidateResponse(body);
            if (!call.isCanceled()) DeepSeekPricing.settle(ticket, parsed.path("usage"));
            return parsed.path("choices").get(0).path("message");
        } finally {
            activeCall.compareAndSet(call, null);
        }
    }

    private static Reply textReply(JsonNode message) {
        return DeepSeekMessageSupport.textReply(message);
    }

    private boolean isTerminalTool(JsonNode toolCalls) {
        return DeepSeekMessageSupport.isTerminalTool(toolCalls, policy);
    }

    private static Reply semanticText(String turnId, String kind, String text) {
        return DeepSeekMessageSupport.semanticText(turnId, kind, text);
    }

    private Reply terminalReply(JsonNode toolCalls, String turnId) throws IOException {
        return DeepSeekMessageSupport.terminalReply(toolCalls, turnId, policy);
    }

    private String runTool(ToolExecutor executor, String callId, String name, String argumentsJson,ToolCallTrace trace) {
        if (Thread.currentThread().isInterrupted()) {
            throw new ModelFailure(Failure.INVALID_TOOL);
        }
        if (executor == null) {
            throw new ModelFailure(Failure.INVALID_TOOL);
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

    private ObjectNode systemMessage(SessionContext ctx, List<FunctionTool> enabledTools, String prompt) {
        return DeepSeekMessageSupport.systemMessage(ctx, enabledTools, prompt, policy);
    }

    private static ObjectNode userMessage(String text) {
        return DeepSeekMessageSupport.userMessage(text);
    }

    private static ObjectNode assistantToolCallsMessage(JsonNode message) {
        return DeepSeekMessageSupport.assistantToolCallsMessage(message);
    }

    private static ObjectNode toolResultMessage(String toolCallId, String content) {
        return DeepSeekMessageSupport.toolResultMessage(toolCallId, content);
    }
}
