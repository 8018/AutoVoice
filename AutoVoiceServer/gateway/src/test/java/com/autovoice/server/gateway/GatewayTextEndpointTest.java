package com.autovoice.server.gateway;

import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GatewayTextEndpointTest {
    @Test void safetyHoldsTextProviderPartialsEvenIfProviderIgnoresItsInstructions() {
        var leaked = new java.util.ArrayList<String>();
        var sink = new com.autovoice.server.businesscatalog.speech.OnlineAudioSink() {
            public void onReplyText(String text, boolean last) { leaked.add(text); }
            public void onChunk(byte[] pcm) { leaked.add("pcm"); }
        };
        var provider = new com.autovoice.server.businesscatalog.speech.OnlineTextProvider() {
            public CompletableFuture<OnlineSpeechResult> processText(String text, SessionContext ctx, String uid) {
                throw new AssertionError("streaming entry expected");
            }
            public CompletableFuture<OnlineSpeechResult> processText(String text, SessionContext ctx, String uid,
                    com.autovoice.server.businesscatalog.speech.OnlineAudioSink outlet) {
                outlet.onReplyText("政治", false);
                outlet.onChunk(new byte[]{1});
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("正常的最终回答"), ""));
            }
        };
        var endpoint = new GatewayTextEndpoint(provider);
        var answer = endpoint.process(endpoint.validate(payload(), session), session, new CompletableFuture<>(), sink);
        assertEquals("正常的最终回答", answer.text());
        assertEquals(java.util.List.of(), leaked);
    }

    @Test void textWithoutAnActionCannotClaimWindowSuccess() {
        for (String receipt : java.util.List.of("车窗都已打开", "车窗全部已经关闭", "车窗已被打开", "车窗都已经被打开了",
                "车窗现已关闭", "所有车窗均已关闭", "车窗现在已经打开了", "车窗没有打开，但已经关闭了")) {
            var endpoint = new GatewayTextEndpoint((text, context, id) -> CompletableFuture.completedFuture(
                    new OnlineSpeechResult(Reply.ofText(receipt), "")));
            var request = endpoint.validate(changed(payload(), "text", "今天几号"), session);
            assertEquals("请再说一次需要的车辆操作", endpoint.process(request, session, new CompletableFuture<>()).speakText());
        }
    }

    @Test void textProviderCannotSubstituteItsOwnTranscriptForWindowPermission() {
        var endpoint = new GatewayTextEndpoint((text, context, id) -> {
            com.autovoice.server.businesscatalog.ActionPolicy.forRequest("开窗", context,
                    com.autovoice.server.businesscatalog.VehicleAgentTools.definitions());
            return CompletableFuture.completedFuture(new OnlineSpeechResult(
                    Reply.ofAction(SegmentPipelineTest.windowIntent(), "车窗已打开"), "打开车窗"));
        });
        for (String text : java.util.List.of("打开空调。", "关窗", "开窗")) {
            var request = endpoint.validate(changed(payload(), "text", text), session);
            var result = endpoint.process(request, session, new CompletableFuture<>());
            assertEquals("开窗".equals(text), result.intent() != null);
            assertEquals("开窗".equals(text), result.speakText().contains("已打开"));
        }
    }

    @Test void safetyRejectsEmbeddedAudioFromTextModelBeforeDelivery() {
        var provider = new GatewayTextEndpoint((text, ctx, uid) -> CompletableFuture.completedFuture(
                new OnlineSpeechResult(Reply.ofAudio("audio/wav", new byte[]{1,2}, "政治", null), "")));
        var answer = provider.process(provider.validate(payload(), session), session, new CompletableFuture<>());
        assertEquals("不支持这个问题，换个别的吧。", answer.text());
        org.junit.jupiter.api.Assertions.assertNull(answer.audio());
    }

    @Test void readAnswerIsOnePlainCandidateWithoutActionOrTask() {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var provider = new GatewayTextEndpoint((text, context, id) -> {
            attempts.incrementAndGet();
            return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("今天十五号，杭州明天有小雨"), ""));
        });
        var request = provider.validate(changed(payload(), "text", "今天几号，杭州明天会下雨吗"), session);
        var answer = provider.process(request, session, new CompletableFuture<>());
        assertEquals("今天十五号，杭州明天有小雨", answer.speakText());
        assertEquals(null, answer.intent());
        assertEquals(null, answer.dialogue());
        assertEquals(1, attempts.get());
    }

    private final SessionContext session = new SessionContext("session-1", "zh-CN", Map.of());
    private final GatewayTextEndpoint endpoint = new GatewayTextEndpoint((text, context, utteranceId) ->
            CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText(text), "")));

    @Test
    void textDeadlineLeavesDeliveryMarginBeforeDeviceProcessingExpires() {
        var observedMs = new java.util.concurrent.atomic.AtomicLong();
        var pending = new CompletableFuture<OnlineSpeechResult>() {
            @Override public CompletableFuture<OnlineSpeechResult> orTimeout(long timeout, java.util.concurrent.TimeUnit unit) {
                observedMs.set(unit.toMillis(timeout));
                completeExceptionally(new java.util.concurrent.TimeoutException("simulated deadline"));
                return this;
            }
        };
        var endpoint = new GatewayTextEndpoint((text, context, id) -> pending);
        var failure = assertThrows(java.util.concurrent.CompletionException.class,
                () -> endpoint.process(endpoint.validate(payload(), session), session,
                        new CompletableFuture<>(), com.autovoice.server.businesscatalog.speech.OnlineAudioSink.NOOP));
        org.junit.jupiter.api.Assertions.assertInstanceOf(java.util.concurrent.TimeoutException.class, failure.getCause());
        assertEquals(45_000L, observedMs.get(), "cloud text must settle before the 50s device deadline");
    }

    @Test
    void validatesIdentityTextAndContextBeforeInvokingProvider() {
        Map<String, Object> valid = payload();
        assertEquals("导航到公司", endpoint.validate(valid, session).text());
        assertCode("BAD_SESSION", changed(valid, "sessionId", "other"));
        assertCode("BAD_TEXT_REQUEST", changed(valid, "text", "  "));
        assertCode("BAD_TEXT_REQUEST", changed(valid, "text", "x".repeat(2001)));
        assertCode("BAD_TEXT_REQUEST", changed(valid, "requestId", "bad id"));
        assertCode("BAD_TEXT_REQUEST", changed(valid, "contextVersion", 2));
        assertCode("BAD_TEXT_REQUEST", changed(valid, "context", Map.of("ignored", true)));
        assertCode("BAD_TEXT_REQUEST", changed(valid, "inputSource", "audio"));
        assertCode("BAD_TEXT_REQUEST", changed(valid, "language", "en-US"));
    }

    @Test
    void unsupportedProviderIsRejected() {
        GatewayTextEndpoint absent = new GatewayTextEndpoint(null);
        assertEquals("UNSUPPORTED_CAPABILITY", assertThrows(GatewayTextEndpoint.InvalidTextRequest.class,
                () -> absent.validate(payload(), session)).code());
    }

    private void assertCode(String code, Map<String, Object> payload) {
        assertEquals(code, assertThrows(GatewayTextEndpoint.InvalidTextRequest.class,
                () -> endpoint.validate(payload, session)).code());
    }

    private static Map<String, Object> changed(Map<String, Object> original, String key, Object value) {
        Map<String, Object> copy = new HashMap<>(original);
        copy.put(key, value);
        return copy;
    }

    private static Map<String, Object> payload() {
        return Map.of("sessionId", "session-1", "requestId", "req-1", "utteranceId", "req-1",
                "segmentId", "text-seg-1", "text", "导航到公司", "language", "zh-CN",
                "inputSource", "text", "contextVersion", 1, "context", Map.of());
    }

    @Test void omittedSubjectsAreCheckedAgainstTheOriginalTopicEvenWithoutAGrant() {
        for (String input : java.util.List.of("开窗", "不要开窗", "车窗是否打开")) {
            for (String receipt : java.util.List.of("已为您关闭了", "好的，已经打开了", "车窗处于关闭状态", "车窗关好了", "已完成开窗操作", "已经为您执行了")) {
                var endpoint = new GatewayTextEndpoint((text, context, id) -> CompletableFuture.completedFuture(
                        new OnlineSpeechResult(Reply.ofText(receipt), "")));
                var request = endpoint.validate(changed(payload(), "text", input), session);
                assertEquals("请再说一次需要的车辆操作", endpoint.process(request, session, new CompletableFuture<>()).speakText(), receipt);
            }
        }
    }
}
