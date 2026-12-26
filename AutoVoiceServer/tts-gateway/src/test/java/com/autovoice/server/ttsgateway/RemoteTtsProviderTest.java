package com.autovoice.server.ttsgateway;

import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.AttemptTicket;
import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import java.util.Base64;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 网关 → tts-server 转发：请求体透传 / base64 回包 / 5xx、空音频、超时 → 异常。 */
class RemoteTtsProviderTest {

    @Test void onlySuccessfulExchangeSettlesUnicodeCharacters() {
        var quotes = new java.util.ArrayList<CostLedger.Quote>();
        var settled = new java.util.ArrayList<Integer>();
        var gate = new StageGate() {
            public boolean tryStart() { return true; }
            public AttemptTicket reserve(AttemptTicket.Reservation reservation) {
                var quote = (CostLedger.Quote) reservation;
                quotes.add(quote);
                int attempt = quotes.size();
                return amount -> {
                    assertEquals(new CostLedger.Amount(200_000, 0, 0, 0, 0, 2, 1), amount);
                    settled.add(attempt);
                };
            }
        };
        server.enqueue(new MockResponse().setResponseCode(503).addHeader("Retry-After","0"));
        server.enqueue(new MockResponse().setBody("{\"mime\":\"audio/wav\",\"dataBase64\":\""
                + Base64.getEncoder().encodeToString(new byte[684]) + "\"}"));
        server.enqueue(new MockResponse().setBody("{}"));
        provider.synthesize("车🚗", ctx("s"), "u", gate);
        assertThrows(RuntimeException.class, () -> provider.synthesize("车🚗", ctx("s"), "u2", gate));
        assertEquals(3, server.getRequestCount());
        assertEquals(java.util.Collections.nCopies(3, new CostLedger.Quote(CostLedger.Service.SAMBERT, 200_000, 1)), quotes);
        assertEquals(java.util.List.of(2), settled);
    }


    private MockWebServer server;
    private RemoteTtsProvider provider;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        provider = new RemoteTtsProvider(new OkHttpClient(),
                server.url("/tts").toString(), 15_000);
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    private static SessionContext ctx(String sessionId) {
        return new SessionContext(sessionId, null, null);
    }

    @Test
    void forwardsTextAndSessionIdAndDecodesBase64() throws Exception {
        byte[] wav = new byte[684];
        server.enqueue(new MockResponse().setBody(
                "{\"mime\":\"audio/wav\",\"dataBase64\":\"" + Base64.getEncoder().encodeToString(wav) + "\"}"));

        Reply reply = provider.synthesize("打开空调", ctx("demo-1"));

        RecordedRequest request = server.takeRequest();
        assertEquals("/tts", request.getPath());
        assertTrue(request.getHeader("Content-Type").startsWith("application/json"));
        String body = request.getBody().readUtf8();
        assertTrue(body.contains("\"text\":\"打开空调\""), "应透传文本: " + body);
        assertTrue(body.contains("\"sessionId\":\"demo-1\""), "应透传 sessionId: " + body);

        assertEquals("audio", reply.kind());
        assertEquals("audio/wav", reply.mime());
        assertArrayEquals(wav, reply.data());
    }

    @Test
    void forwardsUtteranceId() throws Exception {
        MockResponse ok = new MockResponse().setResponseCode(200)
                .setBody("{\"mime\":\"audio/wav\",\"dataBase64\":\"" + Base64.getEncoder().encodeToString(new byte[684]) + "\"}");
        server.enqueue(ok);
        provider.synthesize("你好", ctx("demo-1"), "utt-5");
        RecordedRequest req = server.takeRequest();
        JsonNode body = new ObjectMapper().readTree(req.getBody().readUtf8());
        assertEquals("utt-5", body.get("utteranceId").asText());
    }

    @Test
    void omitsUtteranceIdWhenBlank() throws Exception {
        MockResponse ok = new MockResponse().setResponseCode(200)
                .setBody("{\"mime\":\"audio/wav\",\"dataBase64\":\"" + Base64.getEncoder().encodeToString(new byte[684]) + "\"}");
        server.enqueue(ok);
        provider.synthesize("你好", ctx("demo-1"), "");
        RecordedRequest req = server.takeRequest();
        JsonNode body = new ObjectMapper().readTree(req.getBody().readUtf8());
        assertTrue(body.get("utteranceId") == null, "空 utteranceId 应省略: " + body);
    }

    @Test
    void forwardsSmallFramesInOrderRegardlessOfLanguage() {
        for (String text : java.util.List.of("你好", "Hello", "こんにちは", "สวัสดี")) {
            var wire = new okio.Buffer();
            var expected = new java.io.ByteArrayOutputStream();
            for (int i = 0; i < 12; i++) {
                byte[] bytes = new byte[32];
                java.util.Arrays.fill(bytes, (byte) i);
                wire.writeInt(bytes.length).write(bytes);
                expected.writeBytes(bytes);
            }
            server.enqueue(new MockResponse().setBody(wire.writeInt(0)));
            var out = new java.io.ByteArrayOutputStream();
            provider.streamPcm(text, ctx("s"), "u", out::writeBytes);
            assertArrayEquals(expected.toByteArray(), out.toByteArray());
        }
    }

    @Test
    void rejectsShortStreamFromOlderServerWithoutForwardingIt() {
        server.enqueue(new MockResponse().setBody(new okio.Buffer().writeInt(32).write(new byte[32]).writeInt(0)));
        var out = new java.io.ByteArrayOutputStream();
        assertThrows(IllegalStateException.class, () -> provider.streamPcm("สวัสดี", ctx("s"), "u", out::writeBytes));
        assertEquals(0, out.size());
    }

    @Test
    void serverErrorYieldsRuntimeException() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(500));

        RuntimeException e = assertThrows(RuntimeException.class,
                () -> provider.synthesize("打开空调", ctx("demo-1")));
        assertTrue(e.getMessage().contains("500"), e.getMessage());
    }

    @Test
    void emptyAudioYieldsRuntimeException() throws Exception {
        server.enqueue(new MockResponse().setBody("{\"mime\":\"audio/wav\",\"dataBase64\":\"\"}"));

        RuntimeException e = assertThrows(RuntimeException.class,
                () -> provider.synthesize("打开空调", ctx("demo-1")));
        assertTrue(e.getMessage().contains("empty audio"), e.getMessage());
    }

    @Test
    void timeoutYieldsRuntimeException() throws Exception {
        RemoteTtsProvider slow = new RemoteTtsProvider(new OkHttpClient(),
                server.url("/tts").toString(), 50);
        server.enqueue(new MockResponse().setBody("{\"mime\":\"audio/wav\",\"dataBase64\":\"eA==\"}")
                .setBodyDelay(500, TimeUnit.MILLISECONDS));

        assertThrows(RuntimeException.class, () -> slow.synthesize("打开空调", ctx("demo-1")));
    }
}
