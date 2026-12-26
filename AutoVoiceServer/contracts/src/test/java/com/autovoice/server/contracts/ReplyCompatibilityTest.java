package com.autovoice.server.contracts;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ReplyCompatibilityTest {
    @Test
    void sessionSnapshotAllowsNullAttributesAndRedactsPrivateData() throws Exception {
        var attrs = new HashMap<String, Object>();
        attrs.put("unset", null);
        attrs.put("private", "sensitive");
        var session = new SessionContext("s", "en", attrs, "private-owner", "secret-token", 1, 2, 3);
        attrs.clear();
        assertTrue(session.attrs().containsKey("unset"));
        assertThrows(UnsupportedOperationException.class, () -> session.attrs().clear());
        assertEquals("secret-token", session.withAttr("another", null).resumeToken());
        var printed = session + new ObjectMapper().writeValueAsString(session);
        assertFalse(printed.contains("sensitive") || printed.contains("secret-token") || printed.contains("private-owner"));
    }

    @Test
    void recordConstructorRejectsMismatchedOrUnselectableCandidates() {
        var intent = Intent.of("1.0", "test", "act", Map.of(), 1, "test", null);
        var candidate = SemanticCandidate.llm("t", new SemanticCandidate.Action("action", intent));
        assertThrows(IllegalArgumentException.class,
                () -> new Reply("text", "x", "x", null, null, null, null, candidate, null));
        var miss = SemanticCandidate.nlu("t", new SemanticCandidate.Miss());
        assertThrows(IllegalArgumentException.class,
                () -> new Reply("action", null, "ok", null, null, intent, null, miss, null));
        assertEquals(intent, candidate.reply("t", "ok").intent());
    }
}
