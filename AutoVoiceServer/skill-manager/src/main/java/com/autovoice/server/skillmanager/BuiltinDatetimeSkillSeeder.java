package com.autovoice.server.skillmanager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 首次启动自动在 skill 管理平台注册并启用内置日期时间 skill（builtin-datetime）。
 * 通过 settings 表的幂等标记保证只自动初始化一次：管理员后续在界面修改、停用或删除后，重启不会覆盖。
 */
@Component
@ConditionalOnProperty(name = "autovoice.skill-manager.seed-builtin-datetime",
        havingValue = "true", matchIfMissing = true)
public class BuiltinDatetimeSkillSeeder {

    public static final String SKILL_ID = "builtin-datetime";
    static final String SEEDED_SETTING_KEY = "builtin_skill_seeded:" + SKILL_ID;
    static final String TOOLS_JSON = "[{\"name\":\"" + DatetimeMcpController.TOOL_NAME
            + "\",\"enabled\":true,\"readOnly\":true,\"parallelSafe\":true,"
            + "\"cacheSuccess\":false,\"approvedOperation\":false}]";

    private static final Logger LOG = LoggerFactory.getLogger(BuiltinDatetimeSkillSeeder.class);

    private final SqliteSkillStore store;
    private final SkillService service;
    private final int serverPort;

    public BuiltinDatetimeSkillSeeder(SqliteSkillStore store,
                                      SkillService service,
                                      @Value("${server.port:8083}") int serverPort) {
        this.store = store;
        this.service = service;
        this.serverPort = serverPort;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void seedIfNeeded() {
        if (store.getSetting(SEEDED_SETTING_KEY).isPresent()) {
            return;
        }
        if (service.exists(SKILL_ID)) {
            store.setSetting(SEEDED_SETTING_KEY, "1");
            return;
        }
        String mcpUrl = "http://127.0.0.1:" + serverPort + DatetimeMcpController.PATH;
        service.create(new SkillRequest(
                SKILL_ID,
                "日期时间查询",
                "查询当前日期、时间、星期及指定时区或相对偏移天数（昨天/明天/N天后）的日期时间",
                "llm",
                mcpUrl,
                "",
                "",
                TOOLS_JSON,
                true));
        store.setSetting(SEEDED_SETTING_KEY, "1");
        LOG.info("seeded builtin skill {} -> {}", SKILL_ID, mcpUrl);
    }
}
