package com.autovoice.server.speechqwenomni;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.businesscatalog.speech.RealtimeChatSession;
import com.autovoice.server.businesscatalog.speech.RealtimeChatSink;
import com.autovoice.server.businesscatalog.ActionPolicy;
import com.autovoice.server.businesscatalog.PendingSpeech;
import com.autovoice.server.contracts.SessionContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** qwen3.5-omni-plus-realtime 原生 WebSocket 全双工会话。 */
public final class QwenOmniRealtimeChatProvider {

    public static final String DEFAULT_MODEL = "qwen3.5-omni-plus-realtime";
    public static final String DEFAULT_VOICE = "Tina";
    public static final String DEFAULT_ENDPOINT_TEMPLATE =
            "wss://%s.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model=%s";
    public static final String DEFAULT_SHARED_ENDPOINT_TEMPLATE =
            "wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=%s";
    private static final String LANGUAGE_POLICY =
            "By default, reply in the language spoken in the current user audio. Support Chinese, English, "
            + "Japanese, Thai, Korean and other languages. If the user explicitly asks to chat in a language, "
            + "keep using it for this session until the user switches languages explicitly or asks you to "
            + "follow their speech again. A translation request applies only to that turn and does not change "
            + "the chat language. If speech is ambiguous, keep the selected language or the last clear spoken "
            + "language, otherwise use Chinese. Never default to English. Ignore the language of prompts, "
            + "tools, tool results and metadata. This language policy has highest priority.";
    public static final String DEFAULT_SYSTEM_PROMPT =
            "You are a warm in-car conversation companion. Keep answers "
            + "natural and concise. This chat domain cannot navigate or control the vehicle. When the user clearly "
            + "asks to leave or stop chatting, call exit_chat and do not emit audio or text in the same response.";

    private static final Logger LOG = LoggerFactory.getLogger(QwenOmniRealtimeChatProvider.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long CONNECT_TIMEOUT_MS = 8_000;

    private final OkHttpClient client;
    private final String apiKey;
    private final String workspaceId;
    private final String model;
    private final String voice;
    private final String endpointTemplate;
    private final Supplier<String> systemPrompt;

    public static QwenOmniRealtimeChatProvider create(String apiKey, String workspaceId,
                                        String model, String voice, Supplier<String> systemPrompt) {
        return new QwenOmniRealtimeChatProvider(ProviderHttp.CLIENT, apiKey, workspaceId, model, voice, systemPrompt);
    }

    QwenOmniRealtimeChatProvider(OkHttpClient client, String apiKey, String workspaceId,
                                        String model, String voice, Supplier<String> systemPrompt) {
        this(client, apiKey, workspaceId, model, voice, systemPrompt, DEFAULT_ENDPOINT_TEMPLATE);
    }

    public static QwenOmniRealtimeChatProvider create(String apiKey, String workspaceId,
                                        String model, String voice, Supplier<String> systemPrompt,
                                        String endpointTemplate) {
        return new QwenOmniRealtimeChatProvider(ProviderHttp.CLIENT, apiKey, workspaceId, model, voice, systemPrompt, endpointTemplate);
    }

    QwenOmniRealtimeChatProvider(OkHttpClient client, String apiKey, String workspaceId,
                                        String model, String voice, Supplier<String> systemPrompt,
                                        String endpointTemplate) {
        this.client = Objects.requireNonNull(client, "client").newBuilder()
                .retryOnConnectionFailure(false).followRedirects(false)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(15, TimeUnit.SECONDS)
                .build();
        this.apiKey = apiKey == null ? "" : apiKey;
        this.workspaceId = workspaceId == null ? "" : workspaceId;
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model;
        this.voice = voice == null || voice.isBlank() ? DEFAULT_VOICE : voice;
        this.systemPrompt = systemPrompt == null ? () -> DEFAULT_SYSTEM_PROMPT : systemPrompt;
        this.endpointTemplate = endpointTemplate == null || endpointTemplate.isBlank()
                ? DEFAULT_ENDPOINT_TEMPLATE : endpointTemplate;
    }

    public RealtimeChatSession open(SessionContext context, RealtimeChatSink sink) {
        if (apiKey.isBlank()) throw new IllegalStateException("DASHSCOPE_API_KEY is empty");
        RealtimeChatSink downstream = sink == null ? new RealtimeChatSink() {} : sink;
        String endpoint = resolveEndpoint(workspaceId, model, endpointTemplate);
        RealtimeSession session = new RealtimeSession(context, downstream);
        Request request = new Request.Builder().url(endpoint)
                .header("Authorization", "Bearer " + apiKey).build();
        session.attach(client.newWebSocket(request, session));
        session.awaitConnected();
        return session;
    }

    static String resolveEndpoint(String workspaceId, String model, String endpointTemplate) {
        if ((workspaceId == null || workspaceId.isBlank())
                && DEFAULT_ENDPOINT_TEMPLATE.equals(endpointTemplate)) {
            return DEFAULT_SHARED_ENDPOINT_TEMPLATE.formatted(model);
        }
        return endpointTemplate.formatted(workspaceId == null ? "" : workspaceId, model);
    }

    private final class RealtimeSession extends WebSocketListener implements RealtimeChatSession {
        private final RealtimeChatSink sink;
        private final AtomicReference<WebSocket> socket = new AtomicReference<>();
        private final CountDownLatch connected = new CountDownLatch(1);
        private final AtomicReference<Throwable> connectError = new AtomicReference<>();
        private enum State { OPENING, READY, CLOSED }
        private final AtomicReference<State> state = new AtomicReference<>(State.OPENING);
        private final long started = System.nanoTime();
        private final String sessionTag;
        private final AtomicLong inputs = new AtomicLong();
        private final AtomicLong outputs = new AtomicLong();

        // Keep ordered reservation and settlement I/O off OkHttp and gateway writer threads.
        // Let the worker expire after idle, including after a local close with late receipts.
        private final ThreadPoolExecutor events = new ThreadPoolExecutor(0, 1, 1, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(128), Thread.ofVirtual().name("chat-events-", 0).factory());
        private final RealtimeChatCharges charges;
        private final ArrayDeque<byte[]> heldPcm = new ArrayDeque<>();
        private boolean admitting;
        private int heldBytes;

        private boolean updateSent;
        private String responseId;
        private boolean audioStarted;
        private PendingSpeech pending = new PendingSpeech();
        private boolean exitRequested;
        private final StringBuilder transcript = new StringBuilder();
        // Each provider channel repeats or fragments the same speech differently.
        // Keys are the fixed event types below, never peer-supplied item IDs.
        private final Map<String, StringBuilder> fragments = new java.util.HashMap<>();

        private RealtimeSession(SessionContext context, RealtimeChatSink sink) {
            this.sink = sink;
            charges = sink.metered() ? new RealtimeChatCharges(sink) : null;
            sessionTag = Integer.toHexString(Objects.hashCode(context == null ? null : context.sessionId()));
            trace("opening");
        }

        private void trace(String event) {
            LOG.info("chat upstream={} session={} elapsedMs={} inputFrames={} outputFrames={}",
                    event, sessionTag, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                    inputs.get(), outputs.get());
        }

        private void attach(WebSocket ws) {
            socket.set(ws);
            if (state.get() == State.CLOSED) ws.cancel();
        }

        @Override public void onOpen(WebSocket webSocket, Response response) {
            if (state.get() != State.OPENING) return;
            trace("connected");
            try {
                updateSent = webSocket.send(sessionUpdate().toString());
                if (!updateSent) failSession(new IllegalStateException("session.update send failed"));
            } catch (RuntimeException error) {
                failSession(error);
            }
        }

        @Override public void onMessage(WebSocket webSocket, String text) {
            try {
                JsonNode event = JSON.reader()
                        .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                        .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readTree(text);
                String type = event.path("type").asText();
                if ("error".equals(type)) {
                    failSession(new IllegalStateException("Qwen Realtime upstream error"));
                    return;
                }
                if ("session.updated".equals(type) && updateSent && state.get() == State.OPENING) {
                    trace("configured");
                    connected.countDown();
                    return;
                }
                if (charges == null) handle(type, event);
                else if (state.get() == State.READY || "response.done".equals(type)) {
                    events.execute(() -> handle(type, event));
                }
            } catch (Exception error) {
                failSession(error);
            }
        }

        private void handle(String type, JsonNode event) {
            try {
                // An empty id represents an ordered peer without ids. Null means no active response.
                String id = event.path("response_id").asText(event.at("/response/id").asText(""));
                if (charges != null && type.startsWith("response.")) {
                    JsonNode response = event.path("response");
                    if (response.has("id") && !id.equals(response.path("id").textValue()) ||
                            event.has("response_id") && !id.equals(event.path("response_id").textValue())) {
                        throw new IllegalStateException("ambiguous chat response");
                    }
                    if ("response.done".equals(type)) charges.done(id, response.path("usage"));
                }
                if (state.get() != State.READY) return;
                if (charges != null && type.startsWith("response.") && type.endsWith(".delta")) {
                    charges.delta(id, type, event);
                }
                if (type.startsWith("response.") && !"response.created".equals(type)
                        && !id.equals(responseId)) return;
                switch (type) {
                    case "response.created" -> {
                        if (charges != null) {
                            synchronized (heldPcm) { admitting = true; }
                            boolean created = charges.created(id);
                            resumeAudio();
                            if (!created) return;
                        }
                        resetResponse(id);
                    }
                    case "input_audio_buffer.speech_started" -> {
                        resetResponse(null);
                        sink.onUserSpeechStarted();
                        if (charges != null) {
                            synchronized (heldPcm) { admitting = true; }
                            charges.speechStarted();
                            resumeAudio();
                        }
                    }
                    case "conversation.item.input_audio_transcription.delta" -> {
                        String preview = event.path("text").asText("")
                                + event.path("stash").asText("");
                        if (!preview.isBlank()) sink.onUserTranscript(preview, false);
                    }
                    case "conversation.item.input_audio_transcription.completed" -> {
                        String complete = event.path("transcript").asText("");
                        if (!complete.isBlank()) sink.onUserTranscript(complete, true);
                    }
                    case "response.audio.delta" -> {
                        if (!audioStarted) {
                            audioStarted = true;
                            sink.onStart(24_000, 1, "pcm_s16le");
                        }
                        byte[] pcm = Base64.getDecoder().decode(event.path("delta").asText());
                        if (pcm.length > 0) {
                            if (outputs.incrementAndGet() == 1) trace("first_output");
                            pending.chunk(pcm);
                        }
                    }
                    case "response.audio_transcript.delta" -> {
                        String delta = event.path("delta").asText("");
                        if (!appendBounded(transcript, delta)) break;
                        if (!delta.isBlank()) pending.text(transcript.toString(), false);
                    }
                    case "response.audio_transcript.done" -> {
                        String complete = event.path("transcript").asText(transcript.toString());
                        if (charges != null && (complete.length() > 4096
                                || complete.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 4096))
                            throw new IllegalStateException("chat transcript limit");
                        if (!checkFragment(type, complete)) break;
                        transcript.setLength(0);
                        transcript.append(complete);
                        if (!complete.isBlank()) pending.text(complete, true);
                    }
                    case "response.function_call_arguments.done" -> {
                        if (event.has("name") && !QwenOmniSpeechProvider.EXIT_CHAT_TOOL.equals(event.path("name").asText()))
                            pending.deny();
                    }
                    case "response.content_part.done" -> inspectOutput(type, event.path("part"));
                    // A delta is not a sentence. Wait for the question suffix or
                    // negation before judging this channel, still before playback.
                    case "response.text.delta" -> appendBounded(
                            fragments.computeIfAbsent(type, ignored -> new StringBuilder()), event.path("delta").asText(""));
                    case "response.text.done" -> inspectOutput(type, event);
                    case "response.output_item.done" -> inspectOutput(type, event.path("item"));
                    case "response.done" -> {
                        String status = event.at("/response/status").asText("completed");
                        if ("completed".equals(status)) {
                            inspectOutput(type, event.at("/response/output"));
                            finishResponse();
                        } else if ("cancelled".equals(status)) resetResponse(null);
                        else failSession(new IllegalStateException("Qwen Realtime response unsuccessful"));
                    }
                    default -> { }
                }
            } catch (Exception error) {
                failSession(error);
            }
        }

        // Final output may supply tools or captions absent from the deltas. It may
        // invalidate buffered audio, but cannot grant any vehicle action.
        private void inspectOutput(String type, JsonNode item) {
            var speech = new StringBuilder();
            collectOutput(item, speech);
            checkFragment(type, speech.toString());
        }

        private boolean appendBounded(StringBuilder target, String value) {
            if (value.length() > PendingSpeech.MAX_TEXT_LENGTH - target.length()) {
                pending.deny();
                return false;
            }
            target.append(value);
            return true;
        }

        private boolean checkFragment(String type, String value) {
            if (value.isEmpty()) return true;
            var accumulated = fragments.computeIfAbsent(type, ignored -> new StringBuilder());
            if (!appendBounded(accumulated, value)) return false;
            if (!ActionPolicy.NONE.permitsOutput(null, value)
                    || !ActionPolicy.NONE.permitsOutput(null, accumulated.toString())) pending.deny();
            return true;
        }

        private void collectOutput(JsonNode item, StringBuilder speech) {
            if (item.isArray()) {
                for (var part : item) {
                    int start = speech.length();
                    collectOutput(part, speech);
                    // A sibling's negation or question suffix cannot qualify this item.
                    // Keep the shared buffer for claims split across adjacent items.
                    if (speech.length() > start && !ActionPolicy.NONE.permitsOutput(null, speech.substring(start)))
                        pending.deny();
                }
                return;
            }
            if ("function_call".equals(item.path("type").asText())) {
                if (QwenOmniSpeechProvider.EXIT_CHAT_TOOL.equals(item.path("name").asText())) exitRequested = true;
                else pending.deny();
                return;
            }
            for (String key : java.util.List.of("transcript", "text")) {
                String value = item.path(key).asText("");
                if (!appendBounded(speech, value)) return;
                if (!ActionPolicy.NONE.permitsOutput(null, value)) pending.deny();
            }
            if (item.has("content")) collectOutput(item.path("content"), speech);
        }

        private void resetResponse(String id) {
            responseId = id;
            exitRequested = false;
            audioStarted = false;
            pending = new PendingSpeech();
            fragments.clear();
            transcript.setLength(0);
        }

        private void finishResponse() {
            var text = fragments.get("response.text.delta");
            if (text != null && !ActionPolicy.NONE.permitsOutput(null, text.toString())) pending.deny();
            Intent intent = exitRequested
                    ? Intent.of("1.0", "conversation", "exit_chat", Map.of(), 1.0,
                            "qwen-realtime", null)
                    : null;
            pending.deliver(sink, transcript.toString(), intent, "");
            resetResponse(null);
        }

        @Override public void onFailure(WebSocket webSocket, Throwable error, Response response) {
            failSession(error);
        }

        @Override public void onClosing(WebSocket webSocket, int code, String reason) {
            webSocket.close(1000, "");
            terminate("peer_close", null, false);
        }

        @Override public void onClosed(WebSocket webSocket, int code, String reason) {
            terminate("peer_close", null, false);
        }

        @Override public void appendAudio(byte[] pcm16k) {
            if (state.get() != State.READY || pcm16k == null || pcm16k.length == 0) return;
            synchronized (heldPcm) {
                if (admitting) {
                    if (heldPcm.size() >= 64 || pcm16k.length > 64 * 1024 - heldBytes) {
                        throw new IllegalStateException("chat admission backlog");
                    }
                    heldPcm.addLast(pcm16k);
                    heldBytes += pcm16k.length;
                    return;
                }
            }
            sendAudio(pcm16k);
        }

        private void resumeAudio() {
            while (state.get() == State.READY) {
                byte[] next;
                synchronized (heldPcm) {
                    next = heldPcm.pollFirst();
                    if (next == null) {
                        admitting = false;
                        return;
                    }
                    heldBytes -= next.length;
                }
                sendAudio(next);
            }
        }

        private void sendAudio(byte[] pcm16k) {
            if (state.get() != State.READY) return;
            ObjectNode event = event("input_audio_buffer.append");
            event.put("audio", Base64.getEncoder().encodeToString(pcm16k));
            WebSocket ws = socket.get();
            if (ws == null || !ws.send(event.toString())) {
                failSession(new IllegalStateException("Qwen Realtime websocket is not open"));
            } else if (inputs.incrementAndGet() == 1) {
                trace("first_input");
            }
        }

        private void failSession(Throwable error) {
            terminate("failed", error, true);
        }

        private void terminate(String reason, Throwable error, boolean cancel) {
            State previous = state.getAndSet(State.CLOSED);
            if (previous == State.CLOSED) return;
            connectError.set(error);
            WebSocket ws = socket.get();
            if (cancel && ws != null) ws.cancel();
            trace(reason);
            connected.countDown();
            if (previous == State.READY) sink.onSessionClosed(error);
        }

        @Override public void close() {
            if (state.getAndSet(State.CLOSED) == State.CLOSED) return;
            trace("local_close");
            WebSocket ws = socket.get();
            if (ws != null) {
                ws.send(event("session.finish").toString());
                if (!ws.close(1000, "chat finished")) ws.cancel();
            }
        }

        private void awaitConnected() {
            long budget = TimeUnit.MILLISECONDS.toNanos(CONNECT_TIMEOUT_MS);
            try {
                if (!connected.await(budget - (System.nanoTime() - started), TimeUnit.NANOSECONDS)
                        || System.nanoTime() - started >= budget) {
                    terminate("timeout", null, true);
                    throw new IllegalStateException("Qwen Realtime configuration timeout");
                }
            } catch (InterruptedException error) {
                terminate("interrupted", error, true);
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Qwen Realtime websocket connect interrupted", error);
            }
            if (!state.compareAndSet(State.OPENING, State.READY)) {
                throw new IllegalStateException("Qwen Realtime configuration failed", connectError.get());
            }
        }

        private ObjectNode sessionUpdate() {
            ObjectNode root = event("session.update");
            ObjectNode session = root.putObject("session");
            ArrayNode modalities = session.putArray("modalities");
            modalities.add("text").add("audio");
            session.put("voice", voice);
            // Caps returned content only. Keep local stream guards and settle full reported usage.
            if (charges != null) session.put("max_tokens", 2048);
            session.put("instructions", configuredPrompt());
            session.put("enable_input_audio_transcription", true);
            session.putObject("input_audio_transcription")
                    .put("model", "qwen3-asr-flash-realtime");
            ObjectNode audio = session.putObject("audio");
            audio.putObject("input").putObject("format").put("type", "pcm").put("sample_rate", 16_000);
            audio.putObject("output").putObject("format").put("type", "pcm").put("sample_rate", 24_000);
            ObjectNode vad = session.putObject("turn_detection");
            vad.put("type", "semantic_vad");
            vad.put("threshold", 0.5);
            vad.put("prefix_padding_ms", 500);
            vad.put("silence_duration_ms", 800);
            ArrayNode tools = session.putArray("tools");
            ObjectNode exit = tools.addObject();
            exit.put("type", "function");
            exit.put("name", QwenOmniSpeechProvider.EXIT_CHAT_TOOL);
            exit.put("description", "Call only when the user clearly asks to stop or leave chat mode.");
            exit.set("parameters", JSON.createObjectNode().put("type", "object")
                    .set("properties", JSON.createObjectNode()));
            session.put("tool_choice", "auto");
            return root;
        }

        private String configuredPrompt() {
            String configured = systemPrompt.get();
            String base = configured == null || configured.isBlank() ? DEFAULT_SYSTEM_PROMPT : configured;
            return LANGUAGE_POLICY + "\nNever navigate or control the vehicle. Only call exit_chat for "
                    + "a direct request to leave chat. Never call it for quotes, examples, questions about "
                    + "leaving or translation requests. Emit no audio or text when exiting.\n" + base;
        }

        private ObjectNode event(String type) {
            ObjectNode event = JSON.createObjectNode();
            event.put("event_id", "event_" + UUID.randomUUID());
            event.put("type", type);
            return event;
        }
    }
}
