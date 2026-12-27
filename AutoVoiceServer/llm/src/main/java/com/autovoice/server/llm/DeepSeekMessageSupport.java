package com.autovoice.server.llm;

import com.autovoice.server.businesscatalog.TurnMessages;

import com.autovoice.server.agentloop.ModelToolPolicy;
import com.autovoice.server.businesscatalog.SpeakTexts;
import com.autovoice.server.businesscatalog.VehicleAgentTools;
import com.autovoice.server.contracts.ContentSafetyPolicy;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SemanticCandidate;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.businesscatalog.TravelPlan;
import com.autovoice.server.contracts.SlotValue;
import com.autovoice.server.businesscatalog.context.TaskContext;
import com.autovoice.server.safety.ContentSafety;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * OpenAI-compatible message construction and terminal tool-call reply mapping for {@link DeepSeekLlmProvider}.
 */
final class DeepSeekMessageSupport {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private DeepSeekMessageSupport() {
    }

    /** 无工具调用 → content → text 回复；content 缺失视为 LLM 侧异常。 */
    static Reply textReply(JsonNode message) {
        JsonNode content = message.path("content");
        if (content.isMissingNode() || content.isNull() || content.asText().isBlank()) {
            throw new DeepSeekLlmProvider.ModelFailure(DeepSeekLlmProvider.Failure.MISSING_CONTENT);
        }
        return Reply.ofText(content.asText());
    }

    /** tool_calls 中任一 function.name 是终局工具（car_control / navigate / exit_dialogue）。 */
    static boolean isTerminalTool(JsonNode toolCalls, ModelToolPolicy policy) {
        for (JsonNode tc : toolCalls) {
            String name = tc.path("function").path("name").asText("");
            if (DeepSeekLlmProvider.TOOL_NAME.equals(name) || policy.ownsTerminal(name)
                    || DeepSeekLlmProvider.EXIT_DIALOGUE_TOOL_NAME.equals(name)
                    || DeepSeekLlmProvider.PLAN_TRAVEL_TOOL_NAME.equals(name)) {
                return true;
            }
        }
        return false;
    }

    static Reply semanticText(String turnId, String kind, String text) {
        if (turnId == null || turnId.isBlank()) return Reply.ofText(text);
        return Reply.fromCandidate(SemanticCandidate.llm(turnId, new SemanticCandidate.Text(kind, text)), turnId, text);
    }

    static Reply terminalReply(JsonNode toolCalls, String turnId, ModelToolPolicy policy,
                               List<FunctionTool> enabledTools) throws IOException {
        for (JsonNode tc : toolCalls) {
            String name = tc.path("function").path("name").asText("");
            String arguments = tc.path("function").path("arguments").asText("");
            boolean declared = enabledTools.stream().anyMatch(t -> name.equals(t.name()));
            if (DeepSeekLlmProvider.TOOL_NAME.equals(name)) {
                return carControlReply(arguments, turnId, declared);
            }
            if (!declared) throw new DeepSeekLlmProvider.ModelFailure(DeepSeekLlmProvider.Failure.UNSUPPORTED);
            if (policy.ownsTerminal(name)) {
                return policy.terminal(name, arguments, "llm");
            }
            if (DeepSeekLlmProvider.EXIT_DIALOGUE_TOOL_NAME.equals(name)) {
                var args = VehicleAgentTools.arguments(arguments);
                if (!args.isEmpty()) {
                    throw new DeepSeekLlmProvider.ModelFailure(DeepSeekLlmProvider.Failure.INVALID_TOOL);
                }
                Intent intent = Intent.of("1.0", "conversation", "exit_dialogue", Map.of(), 1.0,
                        "llm.exit-dialogue", arguments);
                return Reply.ofAction(intent, "好的，已退出当前对话");
            }
            if (DeepSeekLlmProvider.PLAN_TRAVEL_TOOL_NAME.equals(name)) {
                var plan = TravelPlan.fromTool(arguments).orElseThrow(() ->
                        new DeepSeekLlmProvider.ModelFailure(DeepSeekLlmProvider.Failure.INVALID_TOOL));
                Intent intent = Intent.of("1.0", "travel", "plan_guide",
                        Map.of("city", SlotValue.stringValue(plan.city()), "days", SlotValue.number(plan.days())),
                        1.0, "llm.plan_travel", arguments);
                return Reply.ofAction(intent, SpeakTexts.speak(intent));
            }
        }
        throw new DeepSeekLlmProvider.ModelFailure(DeepSeekLlmProvider.Failure.UNSUPPORTED);
    }

    private static Reply carControlReply(String arguments, String turnId, boolean declared) throws IOException {
        var args = VehicleAgentTools.arguments(arguments);
        String domain = args.domain();
        String action = args.action();
        if (domain.isBlank() || action.isBlank()) {
            throw new DeepSeekLlmProvider.ModelFailure(DeepSeekLlmProvider.Failure.INVALID_TOOL);
        }
        if ("climate".equals(domain)) return semanticText(turnId, "clarify", "请再说一次需要的空调设置");
        if (!declared || !VehicleAgentTools.validWindowCommand(args)) {
            throw new DeepSeekLlmProvider.ModelFailure(DeepSeekLlmProvider.Failure.UNSUPPORTED);
        }
        Intent intent = Intent.of("1.0", domain, action, Map.of(), 1.0,
                DeepSeekLlmProvider.INTENT_SOURCE, arguments);
        return Reply.ofAction(intent, SpeakTexts.speak(intent));
    }

    /** system 消息（OpenAI 兼容）；prompt 未配置（null/空白）回退内置默认。 */
    static ObjectNode systemMessage(SessionContext ctx, List<FunctionTool> enabledTools,
                                    String prompt, ModelToolPolicy policy) {
        if (prompt == null || prompt.isBlank()) {
            prompt = DeepSeekLlmProvider.DEFAULT_SYSTEM_PROMPT;
        }
        if (enabledTools.stream().anyMatch(t -> DeepSeekLlmProvider.EXIT_DIALOGUE_TOOL_NAME.equals(t.name()))) {
            prompt += DeepSeekLlmProvider.DIALOGUE_CONTROL_POLICY;
        }
        if (enabledTools.stream().anyMatch(t -> DeepSeekLlmProvider.PLAN_TRAVEL_TOOL_NAME.equals(t.name()))) {
            prompt += "\n用户询问城市有什么好玩的、景点推荐、一日游或多日游攻略时，必须调用 plan_travel 识别城市和天数。"
                    + "泛问有什么好玩的按一天处理，显式填写 days=1。不要把行程攻略请求识别成导航；不要在这一步写攻略。";
        }
        prompt += policy.prompt(ModelToolPolicy.Channel.TEXT, ctx, enabledTools) + TurnMessages.policy(ctx)
                + TaskContext.policy(ctx);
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
    static ObjectNode userMessage(String text) {
        ObjectNode m = MAPPER.createObjectNode();
        m.put("role", "user");
        m.put("content", text);
        return m;
    }

    /** assistant 工具调用消息：同一轮调用整体回传，保持 OpenAI tool batch 语义。 */
    static ObjectNode assistantToolCallsMessage(JsonNode message) {
        ObjectNode m = MAPPER.createObjectNode();
        m.put("role", "assistant");
        if (message.path("content").isTextual()) m.put("content", message.path("content").asText());
        m.set("tool_calls", message.path("tool_calls").deepCopy());
        return m;
    }

    /** tool 结果消息：工具执行结果文本回 LLM 续轮。 */
    static ObjectNode toolResultMessage(String toolCallId, String content) {
        ObjectNode m = MAPPER.createObjectNode();
        m.put("role", "tool");
        m.put("tool_call_id", toolCallId);
        m.put("content", content);
        return m;
    }

    static ObjectNode buildChatRequestBody(String model, Double temperature,
                                           List<ObjectNode> messages, List<FunctionTool> tools)
            throws IOException {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("model", model);
        if (temperature != null) root.put("temperature", temperature);
        if (DeepSeekLlmProvider.MODEL.equals(model)) root.putObject("thinking").put("type", "disabled");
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
        return root;
    }

    static JsonNode parseAndValidateResponse(String body) throws IOException {
        JsonNode parsed = DeepSeekPricing.response(body);
        if (parsed == null || parsed.isMissingNode()) {
            throw new DeepSeekLlmProvider.ModelFailure(DeepSeekLlmProvider.Failure.INVALID_JSON);
        }
        if (parsed.hasNonNull("error")) {
            throw new DeepSeekLlmProvider.ModelFailure(DeepSeekLlmProvider.Failure.PROVIDER_ERROR);
        }
        JsonNode choices = parsed.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw new DeepSeekLlmProvider.ModelFailure(DeepSeekLlmProvider.Failure.MISSING_CHOICES);
        }
        JsonNode choice = choices.get(0);
        JsonNode message = choice.path("message");
        if ("content_filter".equals(choice.path("finish_reason").asText())
                || !message.path("refusal").asText("").isBlank()) {
            throw new ContentSafetyPolicy.Blocked();
        }
        ContentSafety.requireAllowed("model", message.path("content").asText(""));
        for (JsonNode tool : message.path("tool_calls")) {
            var function = tool.path("function");
            ContentSafety.requireAllowed("tool-name", function.path("name").asText(""));
            ContentSafety.requireAllowed("tool-arguments", function.path("arguments").asText(""));
        }
        return parsed;
    }
}
