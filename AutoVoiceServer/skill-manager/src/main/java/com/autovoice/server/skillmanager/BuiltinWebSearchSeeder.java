package com.autovoice.server.skillmanager;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
public record BuiltinWebSearchSeeder(SqliteSkillStore store, SkillService service, SkillProperties props) {
    static final String ID = "builtin-web-search";

    @EventListener
    public void seed(ApplicationReadyEvent event) {
        var env = event.getApplicationContext().getEnvironment();
        if (props.serviceToken().isBlank() || env.getProperty("DEEPSEEK_API_KEY", "").isBlank()
                || !env.getProperty("SKILL_MANAGER_SEED_WEB_SEARCH", Boolean.class, true)) return;
        String marker = "builtin_skill_seeded:" + ID;
        if (store.getSetting(marker).isPresent()) return;
        if (!service.exists(ID)) {
            String url = "http://127.0.0.1:" + env.getRequiredProperty("local.server.port") + WebSearchMcpController.PATH;
            service.create(new SkillRequest(ID, "DeepSeek 联网搜索", "本地、国际、指定城市新闻及公开网页搜索",
                    "llm", url, WebSearchMcpController.HEADER, "env:SKILL_SERVICE_TOKEN",
                    """
                    [{"name":"web_search","enabled":true,"readOnly":true,"parallelSafe":true,"cacheSuccess":false}]
                    """, true));
        }
        store.setSetting(marker, "1");
    }
}
