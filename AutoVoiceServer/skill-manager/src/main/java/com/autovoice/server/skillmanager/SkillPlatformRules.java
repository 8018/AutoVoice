package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class SkillPlatformRules {
    private SkillPlatformRules() {}

    public static final List<String> BUILTIN_SKILLS = List.of("core-navigation", "core-safety");
    static final Set<String> RESERVED_TOOL_NAMES = Set.of("car_control", "navigate", "exit_dialogue", "exit_chat",
            "mcp_tools_get", "mcp_tools_execute");

    static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
    static ResponseStatusException notFound(String message) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
    }
    static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
    static ResponseStatusException precondition(String message) {
        return new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, message);
    }

    /** Persist only a non-sensitive session identifier, never a raw cookie or session token. */
    static String safeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return "";
        String value = sessionId.strip();
        if (value.matches("sess-[0-9a-f]{16}")) return value;
        if (value.length() > 64) value = RuntimeManifest.sha256(value).substring(0, 32);
        return "sess-" + RuntimeManifest.sha256(value).substring(0, 16);
    }
}
