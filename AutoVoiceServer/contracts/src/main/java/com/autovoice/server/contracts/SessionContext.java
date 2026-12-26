package com.autovoice.server.contracts;

import java.util.HashMap;
import java.util.Map;

/**
 * 会话上下文(服务端内部对象,非线协议消息)。
 *
 * <p>不可变:attrs 构造时防御性拷贝,{@link #withAttr} 返回新实例。
 * D02a:新增会话所有权与恢复凭据——{@code owner} 为认证主体(设备标识),
 * {@code resumeToken} 为独立于 sessionId 的恢复凭据,时间字段支持过期校验。</p>
 */
@com.fasterxml.jackson.annotation.JsonIgnoreProperties({"attrs", "owner", "resumeToken"})
public record SessionContext(String sessionId, String language, Map<String, Object> attrs,
                             String owner, String resumeToken, long createdAtMs,
                             long lastActiveAtMs, long expiresAtMs) {
    /** Explicit opt-in for in-process ports and typed immutable domain context. Never serialized. */
    public interface Attribute {}

    // A snapshot can contain arrays and mutable JSON trees, including inside collections.
    @Override public Map<String, Object> attrs() {
        return attrs.isEmpty() ? attrs : DialogueJson.attributes(attrs);
    }

    public SessionContext {
        attrs = attrs == null ? Map.of() : DialogueJson.attributes(attrs);
        owner = owner == null ? "" : owner;
        resumeToken = resumeToken == null ? "" : resumeToken;
    }

    @Override public String toString() { return "SessionContext[redacted]"; }

    /** 兼容构造:无主会话(demo/本地路径与内部临时对象),所有权与时间字段取零值。 */
    public SessionContext(String sessionId, String language, Map<String, Object> attrs) {
        this(sessionId, language, attrs, "", "", 0L, 0L, 0L);
    }

    public SessionContext withAttr(String key, Object value) {
        Map<String, Object> copy = new HashMap<>(attrs);
        copy.put(key, value);
        return new SessionContext(sessionId, language, copy,
            owner, resumeToken, createdAtMs, lastActiveAtMs, expiresAtMs);
    }

    /** 活跃续期:lastActive 与过期时间同时推进(滑动过期)。 */
    public SessionContext withActivity(long nowMs, long ttlMs) {
        return new SessionContext(sessionId, language, attrs,
            owner, resumeToken, createdAtMs, nowMs, nowMs + ttlMs);
    }
}
