package com.autovoice.server.skillmcp;

import java.util.Map;
import java.util.function.BiFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Candidate sessions belong to the new generation until publication. A lease owns the retired generation. */
record McpSessionPool(BiFunction<SkillConfig, Long, McpToolSession> factory, long timeoutMs) {
    private static final Logger LOG = LoggerFactory.getLogger(McpSessionPool.class);

    McpSessionPool {
        if (timeoutMs < 1) timeoutMs = 5_000;
    }

    McpToolSession connect(SkillConfig config, Map<String, McpToolSession> next) {
        if (next.containsKey(config.id())) throw new IllegalArgumentException("duplicate source " + config.id());
        try {
            var session = factory.apply(config, timeoutMs);
            next.put(config.id(), session);
            return session;
        } catch (RuntimeException e) {
            LOG.warn("skill {} mcp connect failed, skip", config.id(), e);
            return null;
        }
    }

    void discard(RegistrySnapshot previous, Map<String, McpToolSession> next) {
        next.values().stream().filter(session -> !previous.sessions().containsValue(session)).forEach(McpToolSession::close);
    }

    void retire(RegistrySnapshot previous, Map<String, McpToolSession> next) {
        var retiring = previous.sessions().values().stream().filter(s -> !next.containsValue(s)).toList();
        if (!previous.isIdle()) LOG.info("deferring retirement of {} sessions for v{}", retiring.size(), previous.version());
        previous.retire(() -> retiring.forEach(McpToolSession::close));
    }
}
