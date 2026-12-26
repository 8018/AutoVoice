package com.autovoice.server.skillmanager;

import com.autovoice.server.skillmcp.EndpointCredentials;
import java.util.*;

/** Keep masked form submissions local to the original destination. */
final class ConnectionSecrets {
    private ConnectionSecrets() {}

    static String restore(String input, String saved) {
        if (input == null || input.equals(EndpointCredentials.mask(saved))) return saved;
        if (input.contains("****")) throw SkillPlatformRules.bad("请重新填写连接地址");
        return input;
    }

    static void requireExplicitChange(String url, String header, String value,
                                      String savedUrl, String savedHeader, String savedValue) {
        if (savedValue != null && !savedValue.isBlank() && savedValue.equals(value)
                && (!Objects.equals(url, savedUrl) || !Objects.equals(header, savedHeader)))
            throw SkillPlatformRules.bad("更换地址或认证方式须提供新的凭据引用");
    }

    static void requireCleanAddress(String url) {
        if (url != null && !url.isBlank() && EndpointCredentials.sensitive(url))
            throw SkillPlatformRules.bad("请使用无凭据地址，查询参数以 query:参数名 和独立秘密引用指定");
    }

    static void validate(String url, String header, String reference) {
        if (url.contains("****") || "****".equals(reference)) throw SkillPlatformRules.bad("掩码不能作为凭据");
        if (EndpointCredentials.query(header)) {
            if (!reference.matches("(env:[A-Za-z_][A-Za-z0-9_]*|file:.+)"))
                throw SkillPlatformRules.bad("查询参数需要独立的 env: 或 file: 引用");
            try { EndpointCredentials.inject(url, header, "test"); }
            catch (IllegalArgumentException e) { throw SkillPlatformRules.bad("查询参数名称或地址无效"); }
        }
    }

    static boolean previouslyRevoked(SkillPlatformStore store, String id, String url, String reference) {
        long cutoff = store.revocationWatermarks().getOrDefault(id, -1L);
        if (cutoff < 0) return false;
        var proposed = EndpointCredentials.values(url, reference);
        try (var db = store.legacy().connect(); var q = db.prepareStatement("""
                SELECT revision,body FROM platform_connection_revisions
                WHERE id=? AND revision<=? ORDER BY revision
                """)) {
            q.setString(1, id);
            q.setLong(2, cutoff);
            long expected = 1;
            try (var rows = q.executeQuery()) {
                while (rows.next()) {
                    var old = SkillPlatformModel.JSON.readValue(rows.getString(2), SkillPlatformModel.ConnectionRevision.class);
                    if (rows.getLong(1) != expected || old.revision() != expected++ || !id.equals(old.id())
                            || !old.credentialValid()) throw SkillPlatformRules.conflict("撤销历史损坏");
                    if (!Collections.disjoint(proposed, EndpointCredentials.values(old.mcpUrl(), old.authValue())))
                        return true;
                }
            }
            if (expected - 1 != cutoff) throw SkillPlatformRules.conflict("缺少撤销历史");
            return false;
        } catch (java.sql.SQLException | java.io.IOException e) {
            throw new IllegalStateException("credential history unavailable", e);
        }
    }
}
