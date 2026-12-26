package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.*;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DialogueControlNluTest {

    @Test
    void separatesGuidanceFromDialogueAndAnnouncementControl() {
        for (String text : java.util.List.of("退出导航", "停止导航。", "结束导航", "关闭导航")) {
            var intent = DialogueControlNlu.understand(text).orElseThrow();
            assertEquals("navigation", intent.domain());
            assertEquals("stop_navigation", intent.intent());
            var reply = DialogueControlNlu.reply(text, "turn").orElseThrow();
            assertEquals(SemanticCandidate.Origin.cloud_nlu, reply.candidate().origin());
            assertEquals("turn", reply.candidate().turnId());
            assertEquals(intent, ((SemanticCandidate.Action)reply.candidate().result()).intent());
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () ->
                    new SemanticCandidate.Action("action", Intent.of("1.0","navigation","stop_navigation",
                            java.util.Map.of("target",SlotValue.stringValue("other")),1.0,"test",null)));
        }
        assertTrue(DialogueControlNlu.understand("关闭导航播报").isEmpty());
        assertTrue(DialogueControlNlu.understand("不要停止导航").isEmpty());
    }

    @Test
    void recognizesExactExitAfterWhitespaceAndPunctuationNormalization() {
        Intent intent = DialogueControlNlu.understand(" 退出 当前 对话。 ").orElseThrow();
        assertEquals("conversation", intent.domain());
        assertEquals("exit_dialogue", intent.intent());
        assertEquals(DialogueControlNlu.SOURCE, intent.source());
    }

    @Test
    void doesNotCaptureARequestThatOnlyContainsExitAsPartOfAnotherCommand() {
        assertTrue(DialogueControlNlu.understand("退出导航后回家").isEmpty());
    }
}
