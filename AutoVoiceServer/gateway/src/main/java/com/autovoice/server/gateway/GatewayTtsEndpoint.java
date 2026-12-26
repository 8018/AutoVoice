package com.autovoice.server.gateway;

import com.autovoice.server.safety.ContentSafety;

import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.dialogue.TtsProvider;
import com.autovoice.server.gateway.GatewayDownlink.WriterHandle;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Independent TTS request admission, bounded synthesis and response delivery on the shared socket. */
final class GatewayTtsEndpoint implements AutoCloseable {
    private static final int MAX_TEXT_CHARS = 500;
    private static final int WORKERS = 4;
    private static final int QUEUE_CAPACITY = 64;

    private final TtsProvider provider;
    private final GatewayDownlink downlink;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
            WORKERS, WORKERS, 0L, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(QUEUE_CAPACITY),
            runnable -> {
                Thread thread = new Thread(runnable, "gateway-tts");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.AbortPolicy());

    GatewayTtsEndpoint(TtsProvider provider, GatewayDownlink downlink) {
        this.provider = provider;
        this.downlink = downlink;
    }

    boolean supportsStreaming() { return provider instanceof TtsProvider.Streaming; }

    void request(GatewayConnection st, SessionContext context,
                 Map<String, Object> payload) {
        if (context == null) return; // A valid hello is required before business requests.
        var handle = st.writer;
        if (!(payload.get("text") instanceof String text) || text.isBlank()) return;
        String segmentId = payload.get("segmentId") != null
                ? String.valueOf(payload.get("segmentId")) : null;
        if (text.length() > MAX_TEXT_CHARS) {
            downlink.ttsError(handle, context, segmentId, "TTS_TEXT_TOO_LONG",
                    "tts text exceeds " + MAX_TEXT_CHARS + " chars");
            return;
        }
        String utteranceId = payload.get("utteranceId") != null
                ? String.valueOf(payload.get("utteranceId")) : "";
        var operation = st.beginIndependent(segmentId == null ? new Object() : "tts:" + segmentId);
        if (operation == null) return;
        try {
            boolean stream = Boolean.TRUE.equals(payload.get("stream")) && segmentId != null;
            if (!downlink.drain.enter(true)) {
                operation.close();
                return;
            }
            Runnable task = () -> {
                try (operation) {
                    if (downlink.current(handle) && operation.tryStart()) synthesizeAndSend(handle, context,
                            ContentSafety.blocked("tts", text) ? ContentSafety.REFUSAL : text,
                            segmentId, utteranceId, stream, operation);
                } finally {
                    downlink.drain.leave();
                }
            };
            executor.execute(task);
            operation.onCancel(() -> {
                if (executor.remove(task)) downlink.drain.leave();
            });
        } catch (RejectedExecutionException error) {
            operation.close();
            downlink.drain.leave();
            downlink.ttsError(handle, context, segmentId, "TTS_BUSY", "tts queue is full");
        }
    }

    private void synthesizeAndSend(WriterHandle handle, SessionContext context,
                                   String text, String segmentId, String utteranceId, boolean stream,
                                   GatewayOperation operation) {
        if (!downlink.current(handle)) return;
        var stopped = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            if (stream && provider instanceof TtsProvider.Streaming streaming) {
                long started = System.nanoTime();
                var seq = new java.util.concurrent.atomic.AtomicInteger();
                streaming.streamPcm(text, context, utteranceId, bytes -> {
                    if (System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(60)
                            || stopped.get() || !operation.tryStart() || !downlink.current(handle)
                            || !downlink.sendTts(handle, context, segmentId, Map.of("segmentId", segmentId,
                                "mime", "audio/pcm", "seq", seq.getAndIncrement(), "last", false,
                                "dataBase64", Base64.getEncoder().encodeToString(bytes)))) {
                        stopped.set(true);
                        throw new IllegalStateException("PCM downlink unavailable");
                    }
                }, operation);
                if (!stopped.get() && operation.tryStart()) downlink.sendTts(handle, context, segmentId, Map.of("segmentId", segmentId,
                        "mime", "audio/pcm", "seq", seq.get(), "last", true, "dataBase64", ""));
                return;
            }
            Reply reply = provider.synthesize(text, context, utteranceId, operation);
            if (!downlink.current(handle)) return;
            if (!"audio".equals(reply.kind()) || reply.data() == null || reply.data().length == 0) {
                throw new IllegalStateException("tts returned non-audio reply");
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("mime", reply.mime());
            response.put("dataBase64", Base64.getEncoder().encodeToString(reply.data()));
            response.put("text", text);
            if (segmentId != null) response.put("segmentId", segmentId);
            downlink.sendTts(handle, context, segmentId, response);
        } catch (Exception error) {
            if (!stopped.get() && operation.tryStart()) downlink.ttsError(handle, context, segmentId, "TTS_FAILED", "语音合成失败，请查看文字回复");
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
