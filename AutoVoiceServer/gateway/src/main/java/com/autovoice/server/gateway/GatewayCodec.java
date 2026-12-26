package com.autovoice.server.gateway;

import com.autovoice.protocol.navigation.NavigationWire;

import com.autovoice.server.contracts.dialogue.DialogueProposal;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEvent;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEventResult;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.BusinessContext;
import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.businesscatalog.context.TaskContext;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 网关消息编解码器（shared/protocol.md §2-§4，字段定义以 gateway-messages.schema.json 为准）。
 *
 * <p>统一信封 {@code {"type": "...", "payload": {...}}}：</p>
 * <ul>
 *   <li>{@link #decode}：宽松解析（extra 字段透传），但校验信封与协议必需字段——
 *       {@code type} 必填且为已知消息类型；C→S 消息按 protocol.md §3 校验必需字段
 *       （hello → client/protocolVersion，sessionId 由服务端采纳；audio_start → sessionId/sampleRate/channels/encoding；
 *       audio_end → sessionId/durationMs）；reply 按 schema 校验 kind 及其分支必需字段。</li>
 *   <li>{@link #encode}：只输出本 kind 白名单字段，绝不透传未知字段；null 值字段省略不发送。</li>
 * </ul>
 *
 * <p>失败语义：非法输入抛 {@link IllegalArgumentException}，由调用方（VoiceGatewayHandler）
 * 转换为 error 消息下发。</p>
 */
public final class GatewayCodec {

    public static NavigationTurns.Input navigationInput(String type, Map<?,?> payload) {
        var reference = NavigationWire.parse(type, payload);
        if (reference == null) throw new IllegalArgumentException("navigationContext is required");
        var base = reference.base();
        return new NavigationTurns.Input(reference.turnId(), base == null ? null
                : new Reply.NavigationBase(base.taskId(), base.revision(), base.interactionId()),
                reference.expectationId());
    }

    /** Text input has no ASR metadata. Read-only fallbacks use the ordinary reply even during a stream. */
    public static String finalFrame(SessionContext context, Reply reply, String segmentId,
                                    String requestId, boolean streamed) {
        if (reply.navigation() != null)
            return navigationFrame(context,reply.navigation(),segmentId,requestId,streamed);
        var result = new SegmentPipeline.SegmentResult(reply.text(),reply.speakText(),reply.intent(),"",
                reply.mime(),reply.data(),false,null,0L,reply.dialogue());
        return encode("reply",GatewayDownlink.replyPayload(result,segmentId,requestId,context));
    }

    /** The same exclusive final frame is used by live admission and offline replay. */
    static String navigationFrame(SessionContext context, Reply.NavigationProposal proposal,
                                         String segmentId, String requestId, boolean streamed) {
        if (NavigationTurns.connection(context) == null
                || !(context.attrs().get(NavigationTurns.INPUT) instanceof NavigationTurns.Input input)
                || !input.turnId().equals(proposal.turnId()) || !java.util.Objects.equals(input.base(), proposal.base()))
            throw new IllegalArgumentException("unbound navigation proposal");
        var payload = new LinkedHashMap<String,Object>();
        if (!streamed) payload.put("kind", "navigation");
        payload.put("segmentId", segmentId);
        payload.put("navigationProposal", proposal);
        GatewayDownlink.putConversation(payload, context);
        if (requestId != null) payload.put("requestId", requestId);
        return encode(streamed ? "audio_reply_end" : "reply", payload);
    }

    private static final Set<String> TERMINAL_REASONS = Set.of(
            "SUPERSEDED", "CANCELLED", "TIMED_OUT", "DISCARDED");

    /** 全部合法消息类型（protocol.md §2 消息总览）。 */
    private static final Set<String> TYPES = Set.of(
            "hello", "audio_start", "audio_end", "ready", "decision", "asr_turn_started", "asr_partial", "reply_partial", "document_stream", "news_start", "news_stream", "travel_start", "pending", "turn_terminal", "reply", "error", "bye",
            "tts_request", "tts_response", "cancel_turn", "turn_commit", "audio_reply_start", "audio_reply_end",
            "chat_start", "chat_ready", "chat_finish", "chat_speech_started",
            "text_request",
            "navigation_route_preview", "navigation_route_preview_result", "navigation_query", "navigation_query_result",
            "dialogue_event", "dialogue_event_result", "context_publish", "context_close");

    /** reply 消息的合法 kind。 */
    private static final Set<String> REPLY_KINDS = Set.of("text", "audio", "action", "dialogue", "navigation");

    /** 每类消息 payload 允许输出的字段白名单（encode 只输出白名单字段）。 */
    private static final Map<String, Set<String>> FIELD_WHITELIST = Map.ofEntries(
            Map.entry("hello", Set.of("client", "protocolVersion", "sessionId", "deviceId", "authToken", "capabilities")),
            Map.entry("audio_start", Set.of("turnContext", "requestMemory", "conversationId", "requestId", "sessionId", "sampleRate", "channels", "encoding", "segmentId", "utteranceId",
                    "latitude", "longitude", "locationContext", "attempt", "businessContext", "navigationContext")),
            Map.entry("audio_end", Set.of("sessionId", "durationMs")),
            Map.entry("text_request", Set.of("turnContext", "requestMemory", "conversationId", "sessionId", "requestId", "utteranceId", "segmentId",
                    "text", "language", "inputSource", "contextVersion", "context", "locationContext", "businessContext", "navigationContext")),
            Map.entry("navigation_query", Set.of("sessionId", "operationId", "navigationContext", "queryRef",
                    "action", "stopIds", "refinement", "candidateIds", "evidenceRefs")),
            Map.entry("navigation_query_result", Set.of("sessionId", "operationId", "navigationContext", "queryRef",
                    "action", "status", "resolution", "evidenceRefs")),
            Map.entry("navigation_route_preview", Set.of("sessionId", "navigationContext", "operationId", "origin", "destination", "waypoints", "preference")),
            Map.entry("navigation_route_preview_result", Set.of("navigationContext", "operationId", "status", "routeSetId", "plannedAtMs",
                    "source", "origin", "destination", "waypoints", "preference", "routes")),
            Map.entry("ready", Set.of("sessionId", "language", "resumeToken", "protocolVersion", "serverTime", "sessionState", "capabilities")),
            Map.entry("decision", Set.of("arbiter", "route", "reason", "utteranceId", "timestampMs")),
            Map.entry("asr_turn_started", Set.of("sessionId", "segmentId", "conversationId", "requestId")),
            Map.entry("asr_partial", Set.of("sessionId", "segmentId", "conversationId", "requestId", "text", "isFinal", "chat", "chatId")),
            Map.entry("reply_partial", Set.of("conversationId", "requestId", "segmentId", "text", "isFinal", "chat", "chatId")),
            Map.entry("document_stream", Set.of("conversationId", "requestId", "segmentId", "utteranceId", "format", "operation", "text", "speakText")),
            Map.entry("news_start", Set.of("segmentId", "utteranceId")),
            Map.entry("news_stream", Set.of("conversationId","requestId","segmentId","utteranceId","operation","seq","text","speakText")),
            Map.entry("travel_start", Set.of("segmentId", "utteranceId")),
            Map.entry("turn_terminal", Set.of("utteranceId", "segmentId", "requestId", "reason")),
            Map.entry("pending", Set.of("segmentId", "text")),
            Map.entry("reply", Set.of("navigationProposal", "conversationId", "kind", "text", "speakText", "mime", "dataBase64", "intent", "segmentId", "requestId", "asrText", "actionId", "actionExpiresAtMs", "dialogue", "inReplyToEventId")),
            Map.entry("dialogue_event", Set.of("conversationId","sessionId","eventId","event","businessTaskId","baseRevision","proposalId","expectationId","candidateSetId","candidateId","objectId","reason","commandId","result")),
            Map.entry("dialogue_event_result", Set.of("conversationId","inReplyToEventId","businessTaskId","status","proposalId","committedRevision")),
            Map.entry("error", Set.of("conversationId", "sessionId", "code", "message", "segmentId", "requestId", "chatId")),
            Map.entry("bye", Set.of("sessionId", "reason")),
            Map.entry("tts_request", Set.of("text", "segmentId", "utteranceId", "stream")),
            Map.entry("tts_response", Set.of("mime", "dataBase64", "text", "segmentId", "seq", "last")),
            Map.entry("cancel_turn", Set.of("segmentId", "reason")),
            Map.entry("turn_commit", Set.of("segmentId", "utteranceId")),
            Map.entry("audio_reply_start", Set.of("conversationId", "requestId", "segmentId", "mime", "sampleRate", "channels", "encoding", "chat", "chatId")),
            Map.entry("audio_reply_end", Set.of("navigationProposal", "conversationId", "requestId", "segmentId", "speakText", "intent", "asrText", "chat", "chatId")),
            Map.entry("chat_start", Set.of("sessionId", "chatId")),
            Map.entry("chat_ready", Set.of("sessionId", "chatId")),
            Map.entry("chat_finish", Set.of("sessionId", "chatId")),
            Map.entry("chat_speech_started", Set.of("sessionId", "chatId")),
            Map.entry("context_publish", Set.of("sessionId", "originRecordId", "ver", "domain", "context")),
            Map.entry("context_close", Set.of("sessionId", "originRecordId", "ver", "reason")));

    /** 按 protocol.md §3 校验的消息必需字段（hello 不含 sessionId：客户端不预生成，服务端采纳）。
     *  tts_response 虽是 S→C 消息，与 reply 一样按下行 schema 校验必需字段。 */
    private static final Map<String, List<String>> REQUIRED_FIELDS = Map.ofEntries(
            Map.entry("hello", List.of("client", "protocolVersion")),
            Map.entry("audio_start", List.of("sessionId", "sampleRate", "channels", "encoding")),
            Map.entry("audio_end", List.of("sessionId", "durationMs")),
            Map.entry("text_request", List.of("sessionId", "requestId", "utteranceId", "segmentId",
                    "text", "language", "inputSource", "contextVersion", "context")),
            Map.entry("navigation_route_preview", List.of("sessionId", "operationId", "destination", "preference")),
            Map.entry("navigation_route_preview_result", List.of("operationId", "status", "routes", "waypoints")),
            Map.entry("chat_start", List.of("sessionId")),
            Map.entry("chat_finish", List.of("sessionId")),
            Map.entry("cancel_turn", List.of("segmentId")),
            Map.entry("turn_terminal", List.of("utteranceId", "segmentId", "reason")),
            Map.entry("turn_commit", List.of("segmentId", "utteranceId")),
            Map.entry("audio_reply_start", List.of("segmentId", "mime", "sampleRate", "channels", "encoding")),
            Map.entry("audio_reply_end", List.of("segmentId")),
            Map.entry("tts_request", List.of("text")),
            Map.entry("tts_response", List.of("mime", "dataBase64")),
            Map.entry("context_publish", List.of("sessionId", "originRecordId", "ver", "domain", "context")),
            Map.entry("context_close", List.of("sessionId", "originRecordId", "ver")));

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private GatewayCodec() {
    }

    /** Package-private contract-test view; runtime callers still use decode/encode only. */
    static Set<String> supportedTypes() {
        return TYPES;
    }

    /**
     * 解码一条 JSON 消息。
     *
     * @return {@code {"type": String, "payload": Map<String,Object>}}；payload 恒为 Map，extra 字段透传
     * @throws IllegalArgumentException JSON 非法、缺 type、未知 type、payload 非对象、
     *                                 或按 kind 校验的必需字段缺失
     */
    public static Map<String, Object> decode(String json) {
        return decodeEnvelope(envelope(json));
    }

    // Dispatch needs the validated type even when payload validation fails.
    record Envelope(String type, JsonNode payload) {}

    static Envelope envelope(String json) {
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException("gateway message is not valid json: " + e.getMessage(), e);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("gateway message must be a json object");
        }
        JsonNode typeNode = root.get("type");
        if (typeNode == null || !typeNode.isTextual() || typeNode.asText().isEmpty()) {
            throw new IllegalArgumentException("gateway message missing required 'type' field");
        }
        String type = typeNode.asText();
        if (!TYPES.contains(type)) {
            throw new IllegalArgumentException("unknown gateway message type: " + type);
        }
        return new Envelope(type, root.get("payload"));
    }

    static Map<String, Object> decodeEnvelope(Envelope envelope) {
        String type = envelope.type();
        JsonNode payloadNode = envelope.payload();
        if (payloadNode == null || !payloadNode.isObject()) {
            throw new IllegalArgumentException("gateway message '" + type + "' requires an object payload");
        }
        for (String field : REQUIRED_FIELDS.getOrDefault(type, List.of())) {
            JsonNode v = payloadNode.get(field);
            if (v == null || v.isNull()) {
                throw new IllegalArgumentException("message '" + type + "' missing required field '" + field + "'");
            }
        }
        if (payloadNode.has("turnContext") && !"audio_start".equals(type) && !"text_request".equals(type))
            throw new IllegalArgumentException("turnContext outside input");
        if ("turn_terminal".equals(type)) validateTerminal(payloadNode);
        validateDialogue(type, payloadNode);
        validateTaskContext(type, payloadNode);
        if ("reply".equals(type)) {
            validateReply(payloadNode);
        }
        Map<String, Object> payload = MAPPER.convertValue(payloadNode, new TypeReference<Map<String, Object>>() {
        });
        NavigationWire.parse(type, payload);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", type);
        out.put("payload", payload);
        return out;
    }

    // 与 JSON Schema 的 ECMAScript 空白集合一致。
    private static void validateTerminal(JsonNode payload) {
        payload.fieldNames().forEachRemaining(field -> {
            if (!FIELD_WHITELIST.get("turn_terminal").contains(field))
                throw new IllegalArgumentException("unexpected turn_terminal field");
        });
        for (String field : List.of("utteranceId", "segmentId", "requestId")) {
            if ("requestId".equals(field) && !payload.has(field)) continue;
            JsonNode id = payload.path(field);
            if (!id.isTextual() || id.textValue().matches("[\\p{Z}\\t-\\r\\uFEFF]*"))
                throw new IllegalArgumentException("invalid turn_terminal " + field);
        }
        if (!TERMINAL_REASONS.contains(payload.path("reason").asText()))
            throw new IllegalArgumentException("invalid turn_terminal reason");
    }

    /** reply 按 schema 校验 kind、分支必需字段和规范 intent。 */
    private static void validateReply(JsonNode payload) {
        JsonNode kindNode = payload.get("kind");
        String kind = kindNode != null && kindNode.isTextual() ? kindNode.asText() : null;
        if (kind == null || !REPLY_KINDS.contains(kind)) {
            throw new IllegalArgumentException("reply message requires kind in {text, audio, action}, got: " + kind);
        }
        switch (kind) {
            case "navigation" -> requireField(payload, "navigationProposal");
            case "dialogue" -> {
                if (GatewayNavigationGuards.retired(DialogueProposal.parse(payload.get("dialogue"))))
                    throw new IllegalArgumentException("navigation requires a negotiated proposal");
                for(String field : List.of("text","speakText","mime","dataBase64","intent","actionId","actionExpiresAtMs", "navigationSelectionId","navigationTaskId","navigationTaskRevision","navigationInteractionId","taskDialogVersion"))
                    if(payload.has(field)) throw new IllegalArgumentException("dialogue cannot carry legacy reply fields");
                if(payload.has("inReplyToEventId")) {
                    JsonNode eventId=payload.get("inReplyToEventId");
                    if(!eventId.isTextual() || !eventId.textValue().matches("[A-Za-z0-9_-]{1,128}"))throw new IllegalArgumentException("invalid event identity");
                    for(String field:List.of("segmentId","requestId","asrText"))if(payload.has(field))throw new IllegalArgumentException("control reply cannot carry speech identity");
                }
            }
            case "text" -> {
                requireText(payload, "text");
                requireText(payload, "speakText");
            }
            case "audio" -> {
                requireText(payload, "mime");
                requireText(payload, "dataBase64");
                if (payload.hasNonNull("intent")) validateIntent(payload.get("intent"));
            }
            case "action" -> {
                requireField(payload, "intent");
                requireText(payload, "speakText");
                validateIntent(payload.get("intent"));
            }
            default -> throw new IllegalStateException("validated reply kind is not handled: " + kind);
        }
    }

    private static void validateDialogue(String type, JsonNode payload) {
        if ("dialogue_event".equals(type) || "dialogue_event_result".equals(type)) {
            ObjectNode fields = ((ObjectNode)payload).deepCopy();
            optionalText(fields, "conversationId");
            fields.remove("conversationId");
            if ("dialogue_event".equals(type)) DialogueEvent.parse(fields);
            else DialogueEventResult.parse(fields);
        }
        if ("audio_start".equals(type) || "text_request".equals(type)) {
            if (payload.has("businessContext")) BusinessContext.parse(payload.get("businessContext"));
            for(String key:List.of("navigationSelectionId","navigationTaskId","navigationTaskRevision","navigationInteractionId","taskDialogVersion"))
                if(payload.has(key))throw new IllegalArgumentException("retired navigation identity");
        }
    }

    /** Generic task context stays domain-neutral but has a strict shape and bounded body. */
    private static void validateTaskContext(String type, JsonNode payload) {
        if (TaskContext.PUBLISH.equals(type)) TaskContext.parsePublish(payload);
        else if (TaskContext.CLOSE.equals(type)) TaskContext.parseClose(payload);
    }

    private static void validateIntent(JsonNode intent) {
        if (!intent.isObject()) {
            throw new IllegalArgumentException("reply intent must be an object");
        }
        requireExactText(intent, "schemaVersion", "1.0");
        requireText(intent, "domain");
        requireText(intent, "intent");
        JsonNode slots = intent.get("slots");
        if (slots == null || !slots.isObject()) {
            throw new IllegalArgumentException("reply intent requires object field 'slots'");
        }
        slots.fields().forEachRemaining(entry -> validateSlot(entry.getKey(), entry.getValue()));
        JsonNode confidence = intent.get("confidence");
        if (confidence == null || !confidence.isNumber()
                || confidence.doubleValue() < 0 || confidence.doubleValue() > 1) {
            throw new IllegalArgumentException("reply intent requires numeric confidence in [0, 1]");
        }
        optionalText(intent, "source");
        optionalText(intent, "rawSemantic");
    }

    private static void validateSlot(String name, JsonNode slot) {
        if (!slot.isObject()) {
            throw new IllegalArgumentException("reply intent slot '" + name + "' must be an object");
        }
        JsonNode type = slot.get("type");
        if (type == null || !type.isTextual()
                || !Set.of("number", "enum", "string", "boolean").contains(type.asText())) {
            throw new IllegalArgumentException("reply intent slot '" + name + "' has invalid type");
        }
        requireField(slot, "value");
        JsonNode value = slot.get("value");
        boolean validValue = switch (type.asText()) {
            case "number" -> value.isNumber();
            case "enum", "string" -> value.isTextual();
            case "boolean" -> value.isBoolean();
            default -> false;
        };
        if (!validValue) {
            throw new IllegalArgumentException("reply intent slot '" + name + "' value does not match type '"
                    + type.asText() + "'");
        }
        optionalText(slot, "unit");
    }

    private static void requireField(JsonNode payload, String field) {
        JsonNode v = payload.get(field);
        if (v == null || v.isNull()) {
            throw new IllegalArgumentException("reply message missing required field '" + field + "'");
        }
    }

    private static void requireText(JsonNode payload, String field) {
        JsonNode value = payload.get(field);
        if (value == null || !value.isTextual()) {
            throw new IllegalArgumentException("reply message requires string field '" + field + "'");
        }
    }

    private static void requireExactText(JsonNode payload, String field, String expected) {
        requireText(payload, field);
        if (!expected.equals(payload.get(field).asText())) {
            throw new IllegalArgumentException("reply message field '" + field + "' must be '" + expected + "'");
        }
    }

    private static void optionalText(JsonNode payload, String field) {
        JsonNode value = payload.get(field);
        if (value != null && !value.isNull() && !value.isTextual()) {
            throw new IllegalArgumentException("reply message optional field '" + field + "' must be a string");
        }
    }

    /**
     * 编码一条 JSON 消息：只输出本 kind 白名单字段（未知字段绝不透传），
     * null 值字段省略不发送（如 intent 为 null 时省略）。
     *
     * @param type    合法消息类型
     * @param payload payload 字段表（Map），值为 null 的条目被省略
     * @throws IllegalArgumentException type 未知，或 payload 值无法序列化
     */
    public static String encode(String type, Object payload) {
        if (!TYPES.contains(type)) {
            throw new IllegalArgumentException("unknown gateway message type: " + type);
        }
        JsonNode original = MAPPER.valueToTree(payload);
        if (("reply".equals(type) || "audio_reply_end".equals(type))
                && "navigation".equals(original.at("/intent/domain").asText()))
            throw new IllegalArgumentException("navigation actions cannot be sent on the reply channel");
        if ("turn_terminal".equals(type) && original.path("requestId").isNull())
            throw new IllegalArgumentException("invalid turn_terminal requestId");
        validateDialogue(type, original);
        validateTaskContext(type, original);
        if ("reply".equals(type) && "dialogue".equals(original.path("kind").asText())) validateReply(original);
        if (original.has("navigationContext") || original.has("navigationProposal")
                || type.startsWith("navigation_query") || "navigation".equals(original.path("kind").asText())) {
            NavigationWire.parse(type, MAPPER.convertValue(original, Map.class));
        }
        Set<String> allowed = FIELD_WHITELIST.get(type);
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", type);
        ObjectNode payloadNode = root.putObject("payload");
        if (!(payload instanceof Map<?, ?>) && (payload instanceof DialogueEvent || payload instanceof DialogueEventResult)) {
            payload = MAPPER.convertValue(payload, Map.class);
        }
        if (payload instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key) || entry.getValue() == null) {
                    continue; // 非字符串键或 null 值：一律省略
                }
                if (!allowed.contains(key)) {
                    continue; // 未知字段：绝不透传
                }
                JsonNode valueNode = MAPPER.valueToTree(entry.getValue());
                if (valueNode.isNull()) {
                    continue; // null 字段省略，不发送 null
                }
                payloadNode.set(key, valueNode);
            }
        }
        if ("turn_terminal".equals(type)) validateTerminal(payloadNode);
        try {
            return MAPPER.writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("cannot serialize gateway message '" + type + "': " + e.getMessage(), e);
        }
    }
}
