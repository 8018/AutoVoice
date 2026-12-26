package com.autovoice.server.speechqwenomni;


import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * D06a 在途轮次索引:以 {@link RequestKey} 登记在途 Future,完成即自动移除;
 * 支持按轮次取消与全量取消。替代仅用 utteranceId 的裸 Map,消除跨设备同名
 * 轮次的登记/取消冲突。
 */
public final class TurnIndex<T> {

    private final Map<RequestKey, CompletableFuture<T>> entries = new ConcurrentHashMap<>();

    /** 登记在途 Future;完成(成功/异常)后自动移除。 */
    public void put(RequestKey key, CompletableFuture<T> future) {
        entries.put(key, future);
        future.whenComplete((value, error) -> entries.remove(key, future));
    }

    /** 取消指定主体与会话下某轮次的全部登记，避免跨会话同名轮次互相取消。 */
    public void cancelTurn(String subject, String session, String turn) {
        if (turn == null || turn.isBlank()) {
            return;
        }
        String normalizedSubject = subject == null ? "" : subject;
        String normalizedSession = session == null ? "" : session;
        entries.forEach((key, future) -> {
            if (key.turn().equals(turn)
                    && key.subject().equals(normalizedSubject)
                    && key.session().equals(normalizedSession)) {
                entries.remove(key, future);
                future.cancel(true);
            }
        });
    }

    /** 取消指定轮次的全部登记(仅在无会话上下文的兼容路径使用)。 */
    public void cancelTurn(String turn) {
        if (turn == null || turn.isBlank()) {
            return;
        }
        entries.forEach((key, future) -> {
            if (key.turn().equals(turn)) {
                entries.remove(key, future);
                future.cancel(true);
            }
        });
    }

    /** 全量取消(资源销毁路径)。 */
    public void cancelAll() {
        entries.forEach((key, future) -> {
            entries.remove(key, future);
            future.cancel(true);
        });
    }

    public int size() {
        return entries.size();
    }
}
