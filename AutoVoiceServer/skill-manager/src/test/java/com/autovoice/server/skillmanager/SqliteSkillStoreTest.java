package com.autovoice.server.skillmanager;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

class SqliteSkillStoreTest {

    @Test void capabilitySurvivesRestartLegacyUpdateAndToggleUntilExplicitOptOut() throws Exception {
        var db = tmpDb();
        var store = new SqliteSkillStore(db);
        store.init();
        var service = new SkillService(store, ignored -> {}, System::currentTimeMillis);
        var enabled = new SkillRequest("custom","map","","llm","https://example.com","","","[]",true,List.of("navigation"));
        service.create(enabled);
        var restarted = new SqliteSkillStore(db);
        restarted.init();
        service = new SkillService(restarted, ignored -> {}, System::currentTimeMillis);
        service.update("custom", new SkillRequest("custom","new","","https://example.com","","","[]",true));
        service.setEnabled("custom", false);
        service.setEnabled("custom", true);
        assertEquals(List.of("navigation"), service.list(true).getFirst().capabilities());
        service.update("custom", new SkillRequest("custom","new","","llm","https://example.com","","","[]",true,List.of()));
        assertEquals(List.of(), service.get("custom", true).capabilities());
    }

    private String tmpDb() throws Exception {
        return Files.createTempDirectory("skill-store-test").resolve("skills.db").toString();
    }

    @Test
    void crudAndEnabledFilter() throws Exception {
        SqliteSkillStore store = new SqliteSkillStore(tmpDb());
        store.init();
        SkillRecord a = new SkillRecord("amap-maps", "高德地图", "导航", "https://mcp.example.com/mcp",
                "x-api-key", "secret-1", "[]", true, 100L);
        SkillRecord b = new SkillRecord("weather", "天气", "查天气", "https://mcp2.example.com/mcp",
                "", "", "[]", false, 200L);
        store.upsert(a);
        store.upsert(b);

        assertEquals(2, store.findAll(false).size());
        List<SkillRecord> enabled = store.findAll(true);
        assertEquals(1, enabled.size());
        assertEquals("amap-maps", enabled.get(0).id());
        assertEquals("secret-1", store.findById("amap-maps").authValue()); // 库内存明文
        assertEquals("llm", store.findById("amap-maps").scope());

        // upsert 覆盖：a 改为 disabled 后 enabled 列表应为空；findAll(false) 仍 2 条
        store.upsert(new SkillRecord("amap-maps", "高德地图2", "导航2", "https://mcp.example.com/mcp",
                "x-api-key", "secret-2", "[]", false, 300L));
        assertTrue(store.findAll(true).isEmpty());
        assertEquals(2, store.findAll(false).size());
        assertEquals("secret-2", store.findById("amap-maps").authValue()); // 覆盖生效
    }

    @Test
    void storesChatScopeWithoutAffectingLegacyDefault() throws Exception {
        SqliteSkillStore store = new SqliteSkillStore(tmpDb());
        store.init();
        store.upsert(new SkillRecord("companion", "陪伴", "闲聊", "chat",
                "https://mcp.example.com/mcp", "", "", "[]", true, 1L));
        assertEquals("chat", store.findById("companion").scope());
    }

    @Test
    void settingUpsertAndGet() throws Exception {
        SqliteSkillStore store = new SqliteSkillStore(tmpDb());
        store.init();
        store.setSetting("system_prompt", "你是助手");
        assertEquals(Optional.of("你是助手"), store.getSetting("system_prompt"));
    }

    @Test
    void settingAbsentReturnsEmpty() throws Exception {
        SqliteSkillStore store = new SqliteSkillStore(tmpDb());
        store.init();
        assertEquals(Optional.empty(), store.getSetting("system_prompt"));
    }

    @Test
    void settingEmptyValueStored() throws Exception {
        SqliteSkillStore store = new SqliteSkillStore(tmpDb());
        store.init();
        store.setSetting("system_prompt", "");
        assertEquals(Optional.of(""), store.getSetting("system_prompt"));
    }
}
