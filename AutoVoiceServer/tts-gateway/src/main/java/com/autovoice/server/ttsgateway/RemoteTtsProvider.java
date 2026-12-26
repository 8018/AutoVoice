package com.autovoice.server.ttsgateway;

import com.autovoice.server.contracts.AttemptTicket;
import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.invite.ProviderPricing;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.dialogue.TtsProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.IOException;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

/**
 * 远程 TTS 转发（M4 TTS 独立服务）：网关不再本地合成，HTTP POST 到独立 tts-server 的
 * {@code /tts} 端点（body {@code {text, sessionId}} → {@code {mime, dataBase64}}，内部
 * 协议见 runbook，不进对外契约），合成归 TTS 服务侧，缓存归端侧。
 *
 * <p>失败/超时 → {@link RuntimeException}（TTS 失败由调用方降级为文本回复，语义与
 * 本地合成一致，设备协议不变——仍走接入网关）。超时 15s 与 AliyunTtsProvider 对齐。</p>
 */
public final class RemoteTtsProvider implements TtsProvider.Streaming {

    // Request-local. A follow-up replaces the failed exchange's ticket, leaving its hold intact.
    private static final class Billing {
        final CostLedger.Amount amount;
        AttemptTicket ticket = AttemptTicket.FREE;

        Billing(String text) { amount = ProviderPricing.speech(text); }

        void complete() { ticket.settle(amount); }
    }

    private static final long CALL_TIMEOUT_MS = 15_000;
    private static final MediaType JSON = MediaType.get("application/json");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final OkHttpClient client;
    private final okhttp3.HttpUrl url;
    private final long timeoutMs;

    public RemoteTtsProvider(String remoteUrl) {
        this(ProviderHttp.CLIENT, remoteUrl);
    }

    RemoteTtsProvider(OkHttpClient client, String remoteUrl) {
        this(client, remoteUrl, CALL_TIMEOUT_MS);
    }

    /** 测试用：可注入短超时，避免超时用例等满 15s。 */
    RemoteTtsProvider(OkHttpClient client, String remoteUrl, long timeoutMs) {
        this.client = client.newBuilder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .addNetworkInterceptor(chain -> {
                    var request = chain.request();
                    var gate = java.util.Objects.requireNonNull(request.tag(StageGate.class));
                    var billing = java.util.Objects.requireNonNull(request.tag(Billing.class));
                    billing.ticket = ProviderPricing.reserveSpeech(gate, billing.amount);
                    return chain.proceed(request);
                }).build();
        this.url = okhttp3.HttpUrl.get(remoteUrl);
        this.timeoutMs = timeoutMs;
    }

    @Override
    public Reply synthesize(String text, SessionContext ctx) {
        return synthesize(text, ctx, "");
    }

    /** 3 参版：utteranceId 随请求 body 透传 tts-server（非空才带，兼容旧协议）。 */
    @Override
    public Reply synthesize(String text, SessionContext ctx, String utteranceId) {
        return synthesize(text, ctx, utteranceId, StageGate.OPEN);
    }

    @Override public Reply synthesize(String text, SessionContext ctx, String utteranceId, StageGate gate) {
        var call = request(url, text, ctx, utteranceId, gate);
        try (var registration = gate.onCancel(call::cancel)) {
            gate.start();
            Reply reply = fetch(call);
            call.request().tag(Billing.class).complete();
            return reply;
        } catch (RuntimeException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("tts cancellation cleanup failed", error);
        }
    }

    @Override
    public void streamPcm(String text, SessionContext ctx, String utteranceId, java.util.function.Consumer<byte[]> sink) {
        streamPcm(text, ctx, utteranceId, sink, StageGate.OPEN);
    }

    @Override public void streamPcm(String text, SessionContext ctx, String utteranceId,
                                    java.util.function.Consumer<byte[]> sink, StageGate gate) {
        var call = request(url.newBuilder().addPathSegment("stream").build(), text, ctx, utteranceId, gate);
        try (var registration = gate.onCancel(call::cancel); Response response = call.execute()) {
            if (!response.isSuccessful() || response.body() == null)
                throw new IOException("tts stream http " + response.code());
            var input = new java.io.DataInputStream(response.body().byteStream());
            var audio = new SpeechAudio(sink);
            int total = 0;
            while (true) {
                int size = input.readInt();
                if (size == 0) {
                    SpeechAudio.checkLength("pcm", total);
                    call.request().tag(Billing.class).complete();
                    return;
                }
                if (size <= 0 || size > MAX_FRAME_BYTES || (size & 1) != 0 || (total += size) > 8_388_608)
                    throw new IOException("invalid PCM frame");
                byte[] frame = new byte[size];
                input.readFully(frame);
                audio.accept(frame);
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (RuntimeException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("tts cancellation cleanup failed", error);
        }
    }

    private okhttp3.Call request(okhttp3.HttpUrl endpoint, String text, SessionContext ctx, String utteranceId,
                                 StageGate gate) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("text", text);
        body.put("sessionId", ctx == null ? null : ctx.sessionId());
        if (utteranceId != null && !utteranceId.isBlank()) {
            body.put("utteranceId", utteranceId);
        }
        Request request = new Request.Builder().url(endpoint).tag(StageGate.class, gate)
                .tag(Billing.class, new Billing(text))
                .post(RequestBody.create(body.toString(), JSON))
                .build();
        okhttp3.Call call = client.newCall(request);
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS); // per-call 超时（共享 client 不改全局）
        return call;
    }

    private Reply fetch(okhttp3.Call call) {
        try (Response response = call.execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                throw new RuntimeException("tts remote http " + response.code());
            }
            JsonNode root = MAPPER.readTree(response.body().bytes());
            String mime = root.path("mime").asText("audio/wav");
            byte[] data = Base64.getDecoder().decode(root.path("dataBase64").asText(""));
            if (data.length == 0) {
                throw new RuntimeException("tts remote empty audio");
            }
            if ("audio/wav".equals(mime)) SpeechAudio.checkLength("wav", data.length);
            if ("audio/pcm".equals(mime)) SpeechAudio.checkLength("pcm", data.length);
            return Reply.ofAudio(mime, data);
        } catch (IOException | RuntimeException e) {
            if (e instanceof RuntimeException re) {
                throw re; // 服务端明确失败（非 2xx / 空音频 / 坏 JSON）
            }
            throw new RuntimeException("tts remote failed: " + e.getMessage(), e);
        }
    }
}
