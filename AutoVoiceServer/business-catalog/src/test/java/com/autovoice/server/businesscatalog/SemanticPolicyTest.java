package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SemanticCandidate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SemanticPolicyTest {
    @Test
    void originsAreCheckedForTextAudioAndPreBoundReplies() {
        var stop = Intent.of("1.0", "navigation", "stop_navigation", Map.of(), 1, "test", null);
        var climate = Intent.of("1.0", "climate", "apply", Map.of(), 1, "test", null);
        for (var intent : List.of(stop, climate)) {
            var action = SemanticPolicy.action(intent);
            var llm = SemanticCandidate.llm("t", action);
            var nlu = SemanticCandidate.nlu("t", action);
            assertTrue(SemanticPolicy.accepts(nlu));
            assertFalse(SemanticPolicy.accepts(llm));
            assertThrows(IllegalArgumentException.class, () -> SemanticPolicy.bindLlm(Reply.fromCandidate(llm, "t", "ok"), "t"));
            assertThrows(IllegalArgumentException.class, () -> SemanticPolicy.bindLlm(Reply.ofAction(intent, "ok"), "t"));
            assertThrows(IllegalArgumentException.class, () ->
                    SemanticPolicy.bindLlm(Reply.ofAudio("audio/pcm", new byte[]{1}, "ok", intent), "t"));
            var device = new SemanticCandidate("1.0", "t", SemanticCandidate.Origin.device_command, action);
            assertEquals(intent == stop, SemanticPolicy.accepts(device));
        }
    }

    @Test
    void deviceHintRequiresTheSameTurnAndAnOpenQuestion() {
        var turn = new BusinessTurn("t", "navigation", true, 1, Map.of("expectation", "select"), null, List.of());
        assertTrue(TurnMessages.deviceNavigationAnswer(turn, "t", "第二个"));
        assertFalse(TurnMessages.deviceNavigationAnswer(turn, "stale", "第二个"));
        assertFalse(TurnMessages.deviceNavigationAnswer(turn.filtered(v -> false), "t", "第二个"));
    }
    @Test void memoryProjectionHonorsBindingAndOmitsEmptyAssistant() {
        var memory = new com.autovoice.server.contracts.RequestMemory("c", "r", 1, List.of(
                new com.autovoice.server.contracts.RequestMemory.Turn("a", "question", "")));
        var ctx = new com.autovoice.server.contracts.SessionContext("s", "zh",
                Map.of("requestMemory", memory, "conversationId", "c", "requestId", "r"));
        var messages = new java.util.ArrayList<String>();
        TurnMessages.appendMessages(ctx, (role, msg) -> messages.add(role + ":" + msg));
        assertEquals(List.of("user:question"), messages);
        assertThrows(IllegalArgumentException.class, () ->
                TurnMessages.appendMessages(ctx.withAttr("requestId", "other"), (role, msg) -> fail()));
    }
}
