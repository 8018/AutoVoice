package com.autovoice.server.skillmcp;

import java.util.Map;
import java.util.Set;
import com.autovoice.server.contracts.tools.FunctionTool.ToolCapability;

/**
 * D11a 不可变运行时配置快照:工具连接、工具归属、能力绑定与两个 system prompt
 * 属于同一版本,一次性原子发布——请求不会看到"旧 schema 配新连接"的混合版本。
 *
 * <p>D11b 版本租约:{@link #acquire()} 持有期内,本版本的连接不得被退役
 * (旧连接延迟关闭);租约释放后才允许退役。版本号单调递增,可用于遥测追溯。</p>
 */
public final class RegistrySnapshot {

    private final long version;
    private final Map<String, McpToolSession> sessions;
    private final Map<String, McpToolSession> toolOwners;
    private final Map<String, ToolCapability.Binding> bindings;
    private final String systemPrompt;
    private final String chatSystemPrompt;
    private final long createdAtMs;
    private final PlatformConfig platform;
    private final Set<String> driftedTools;
    private final Map<String,String> bindingSources;
    private int activeLeases;
    private Runnable retirement;

    RegistrySnapshot(long version, Map<String,McpToolSession> sessions, Map<String,McpToolSession> toolOwners,
                     Map<String,ToolCapability.Binding> bindings, String systemPrompt, String chatSystemPrompt,
                     long createdAtMs) {
        this(version, sessions, toolOwners, bindings, systemPrompt, chatSystemPrompt, createdAtMs,
                PlatformConfig.disabled(), Set.of());
    }

    RegistrySnapshot(long version, Map<String,McpToolSession> sessions, Map<String,McpToolSession> toolOwners,
                     Map<String,ToolCapability.Binding> bindings, String systemPrompt, String chatSystemPrompt,
                     long createdAtMs, PlatformConfig platform, Set<String> driftedTools) {
        this(version, sessions, toolOwners, bindings, systemPrompt, chatSystemPrompt, createdAtMs, platform,
                driftedTools, Map.of());
    }

    RegistrySnapshot(long version, Map<String,McpToolSession> sessions, Map<String,McpToolSession> toolOwners,
                     Map<String,ToolCapability.Binding> bindings, String systemPrompt, String chatSystemPrompt,
                     long createdAtMs, PlatformConfig platform, Set<String> driftedTools,
                     Map<String,String> bindingSources) {
        this.bindings = immutable(bindings);
        this.bindingSources = immutable(bindingSources);
        this.sessions = immutable(sessions);
        this.toolOwners = immutable(toolOwners);
        this.version = version;
        this.systemPrompt = systemPrompt == null ? "" : systemPrompt;
        this.chatSystemPrompt = chatSystemPrompt == null ? "" : chatSystemPrompt;
        this.createdAtMs = createdAtMs;
        this.platform = platform == null ? PlatformConfig.disabled() : platform;
        this.driftedTools = driftedTools == null ? Set.of() : Set.copyOf(driftedTools);
    }

    /** 空快照(启动态/平台不可达时的初值)。 */
    public static RegistrySnapshot empty() {
        return new RegistrySnapshot(0, Map.of(), Map.of(), null, "", "", 0L);
    }

    public long version() {
        return version;
    }

    public Map<String, McpToolSession> sessions() {
        return sessions;
    }

    public Map<String, McpToolSession> toolOwners() {
        return toolOwners;
    }

    private static <T> Map<String,T> immutable(Map<String,T> source) {
        return source == null ? Map.of() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(source));
    }

    Map<String,ToolCapability.Binding> bindings() { return bindings; }

    public <T extends ToolCapability.Binding> java.util.Optional<T> capability(Class<T> type) {
        return bindings.values().stream().filter(type::isInstance).map(type::cast).findFirst();
    }

    public String systemPrompt() {
        return systemPrompt;
    }

    public String chatSystemPrompt() {
        return chatSystemPrompt;
    }

    public PlatformConfig platform() {
        return platform;
    }

    public boolean managed() {
        return platform.managed();
    }

    public Set<String> driftedTools() {
        return driftedTools;
    }

    public String bindingSource(String key) {
        return bindingSources.get(key);
    }

    public long createdAtMs() {
        return createdAtMs;
    }

    /** 工具总数(遥测/日志用)。 */
    public int toolCount() {
        return sessions.values().stream().mapToInt(session -> session.tools().size()).sum();
    }

    // ---------- D11b 请求侧租约 ----------

    /**
     * 取一个版本租约:持有期内本快照不得被退役(旧连接延迟关闭);关闭幂等。
     */
    public synchronized Lease acquire() {
        if (retirement != null) throw new IllegalStateException("snapshot retired");
        return new Lease();
    }

    public final class Lease implements AutoCloseable {
        private boolean closed;
        private Lease() { activeLeases++; }
        /** A tool worker may outlive the model loop after cancellation. */
        Lease retain() {
            synchronized (RegistrySnapshot.this) {
                if (closed) throw new IllegalStateException("request closed");
                return new Lease();
            }
        }
        @Override public void close() {
            Runnable action;
            synchronized (RegistrySnapshot.this) {
                if (closed) return;
                closed = true;
                action = --activeLeases == 0 ? retirement : null;
            }
            if (action != null) action.run();
        }
    }

    void retire(Runnable action) {
        synchronized (this) {
            if (retirement != null) return;
            retirement = action;
            if (activeLeases != 0) return;
        }
        action.run();
    }

    public synchronized int activeLeases() { return activeLeases; }
    public boolean isIdle() { return activeLeases() == 0; }
}
