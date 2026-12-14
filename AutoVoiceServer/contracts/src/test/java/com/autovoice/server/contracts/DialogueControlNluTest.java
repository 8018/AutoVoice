package com.autovoice.server.contracts;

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
            assertTrue(DialogueControlNlu.reply(text, "turn").isPresent());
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
