package com.autovoice.server.gateway;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MarkdownSpeechTest {
    @Test void downlinkSeparatesSpeechOnlyForNegotiatedClients() throws Exception {
        var messages = new java.util.ArrayList<String>();
        var session = DialogueWireRuntimeTest.session(messages);
        var downlink = new GatewayDownlink();
        var writer = downlink.register(session, 1);
        var result = new SegmentPipeline.SegmentResult("## 北京新闻", "## 北京新闻", null, "");
        for (boolean enabled : new boolean[]{false, true}) {
            var context = SegmentPipelineTest.CTX.withAttr("markdown_reply", enabled);
            downlink.sendReply(session, result, "seg", "request", context);
            GatewayWriteOrderTest.awaitWrites(writer);
            var payload = (java.util.Map<?, ?>) GatewayCodec.decode(messages.getLast()).get("payload");
            assertEquals("## 北京新闻", payload.get("text"));
            assertEquals(enabled ? "text/markdown" : null, payload.get("mime"));
            assertEquals(enabled ? "北京新闻" : "## 北京新闻", payload.get("speakText"));
        }
        downlink.release(writer);
    }

    @Test void speechKeepsSourcesAndDatesWithoutFormatting() {
        assertEquals("上海新闻\n地铁新线通车\n来源 上海发布 12月13日\n气温 -2°C",
                MarkdownSpeech.plain("## 上海新闻\n\n**地铁新线通车**\n\n来源 [上海发布](https://example.org/a) 12月13日\n\n- 气温 -2°C"));
        assertEquals("请查看屏幕上的内容。", MarkdownSpeech.plain("https://example.org/"));
        assertEquals("空调设为 23.5 度", MarkdownSpeech.plain("空调设为 23.5 度"));
    }
}
