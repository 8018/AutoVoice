package com.autovoice.server.skillmanager;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;

import com.autovoice.server.contracts.tools.FunctionTool.CapabilityDescriptor;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

@SpringBootTest(properties = {
        "autovoice.skill-manager.db-path=${java.io.tmpdir}/skill-mgr-test-${random.uuid}.db",
        "autovoice.skill-manager.admin-token=admin-secret",
        "autovoice.skill-manager.service-token=svc-secret",
        "autovoice.skill-manager.gateway-webhook-url=",
        "autovoice.skill-manager.seed-builtin-datetime=false",
        "autovoice.skill-manager.legacy-writes-enabled=true"})
@AutoConfigureMockMvc
class SkillControllerTest {

    @Autowired MockMvc mvc;
    @Autowired SqliteSkillStore store;
    @MockBean RuntimeManifestClient runtime;
    static final ObjectMapper MAPPER = new ObjectMapper();
    static final CapabilityDescriptor NAV = new CapabilityDescriptor("navigation", "导航解析", "1",
            "llm", "resolve_navigation", List.of("maps_geo"), List.of("maps_text_search", "maps_around_search"),
            List.of("maps_search_detail", "maps_regeocode"), true, List.of("amap-maps"));
    static final CapabilityDescriptor LOOKUP = new CapabilityDescriptor("lookup", "只读检索", "2",
            "llm", "lookup_read_only", List.of("search"), List.of(), List.of(), false, List.of());
    static final String MAPS = tools("maps_geo", "maps_text_search");

    private static String tools(String... names) {
        return java.util.Arrays.stream(names).map(name -> "{\"name\":\"" + name + "\",\"enabled\":true}")
                .collect(java.util.stream.Collectors.joining(",", "[", "]"));
    }

    static RuntimeManifest installed(List<RuntimeManifest.Source> sources, List<RuntimeManifest.Binding> bindings) {
        return RuntimeManifest.create("one", "a".repeat(40), 1, 123, "ok", "hidden", sources,
                List.of(NAV, LOOKUP), bindings, "amap", Map.of(), "example");
    }

    private String candidate(String id, String scope, String tools, String... capabilities) throws Exception {
        return MAPPER.writeValueAsString(Map.of("id", id, "scope", scope, "enabled", true,
                "toolsJson", tools, "capabilities", List.of(capabilities)));
    }

    @BeforeEach
    void cleanDb() {
        doThrow(new ResponseStatusException(HttpStatus.CONFLICT)).when(runtime).installation();
        store.delete("amap-maps");
        store.delete("custom");
        store.delete("other");
    }

    @Test void customIdAndLegacyDeclarations() throws Exception {
        doReturn(installed(List.of(), List.of())).when(runtime).installation();
        var admin = new Cookie("skill_admin", login());
        mvc.perform(post("/api/skills").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(candidate("custom", "llm", MAPS, "navigation")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.capabilities[0]").value("navigation"));
        mvc.perform(put("/api/skills/custom").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"legacy client\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.capabilities[0]").value("navigation"))
                .andExpect(jsonPath("$.toolsJson").value(MAPS));
        mvc.perform(put("/api/skills/custom").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scope\":\"chat\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value(containsString("chat")));
        mvc.perform(put("/api/skills/custom").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(candidate("custom", "chat", MAPS)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.capabilities").isEmpty());
        mvc.perform(put("/api/skills/custom").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"capabilities\":[\"navigation\"]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value(containsString("chat")));
        createSkill();
        mvc.perform(put("/api/skills/amap-maps").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"capabilities\":[]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.capabilities").isEmpty());
    }

    @Test void missingToolsExplainBinding() throws Exception {
        doReturn(installed(List.of(), List.of())).when(runtime).installation();
        var admin = new Cookie("skill_admin", login());
        mvc.perform(post("/api/skills").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(candidate("custom", "llm", tools("maps_around_search"), "navigation")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value(containsString("maps_geo")));
        mvc.perform(post("/api/skills").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(candidate("custom", "llm", tools("maps_geo"), "navigation")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value(containsString("maps_text_search")))
                .andExpect(jsonPath("$.error").value(containsString("maps_around_search")));
        mvc.perform(post("/api/skills").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(candidate("custom", "llm", tools("resolve_navigation"), "navigation")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value(containsString("resolve_navigation")));
        mvc.perform(post("/api/skills").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(candidate("custom", "llm", MAPS, "unknown")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value(containsString("unknown")));
        mvc.perform(post("/api/skills").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(candidate("custom", "llm", MAPS, "navigation")))
                .andExpect(status().isOk());
        mvc.perform(post("/api/skills").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(candidate("other", "llm", MAPS, "navigation")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value(containsString("custom")));
        mvc.perform(post("/api/skills").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(candidate("other", "llm", tools("maps_geo"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value(containsString("maps_geo")));
        mvc.perform(get("/api/skills/other").cookie(admin)).andExpect(status().isNotFound());
    }

    @Test void emptySelectionNeedsDiscoveryAtThisRevision() throws Exception {
        var admin = new Cookie("skill_admin", login());
        var source = new RuntimeManifest.Source("custom", 12, "llm", null,
                List.of(new FunctionTool("search", "sensitive schema", "{}")), true);
        var binding = new RuntimeManifest.Binding("custom", "llm", "lookup", "lookup_read_only", "active", List.of());
        doReturn(installed(List.of(source), List.of(binding))).when(runtime).installation();
        mvc.perform(get("/api/admin/capabilities").cookie(admin))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.capabilities[1].name").value("lookup"))
                .andExpect(jsonPath("$.bindings[0].status").value("active"))
                .andExpect(jsonPath("$.revisions.custom").value(12))
                .andExpect(jsonPath("$.sources").doesNotExist());
        var request = candidate("custom", "llm", "[]", "lookup");
        for (long revision : List.of(11L, 12L)) {
            store.upsert(new SkillRecord("custom", "", "", "", "", "", "[]", true, revision));
            mvc.perform(put("/api/skills/custom").cookie(admin).contentType(MediaType.APPLICATION_JSON).content(request))
                    .andExpect(revision == 12 ? status().isOk() : status().isConflict());
        }
        mvc.perform(get("/api/skills/custom").cookie(admin))
                .andExpect(jsonPath("$.capabilities[0]").value("lookup"));
        mvc.perform(put("/api/skills/custom").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mcpUrl\":\"https://other.invalid\"}"))
                .andExpect(status().isConflict());
    }

    @Test void retiredCapabilitySurvivesEditsAndCannotBeSilentlyClearedOrReenabled() throws Exception {
        var admin = new Cookie("skill_admin", login());
        store.upsert(new SkillRecord("custom", "", "", "llm", "", "", "", "[]", false, 12, List.of("retired")));
        doReturn(installed(List.of(), List.of())).when(runtime).installation();
        mvc.perform(put("/api/skills/custom").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"renamed\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.capabilities[0]").value("retired"));
        mvc.perform(put("/api/skills/custom").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"capabilities\":[]}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value(containsString("retired")));
        mvc.perform(patch("/api/skills/custom/enabled").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value(containsString("retired")));
        mvc.perform(get("/api/skills/custom").cookie(admin)).andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.capabilities[0]").value("retired"));
    }

    @Test void reenableChecksForConflictsWithImplicitLegacyBinding() throws Exception {
        var admin = new Cookie("skill_admin", login());
        doReturn(installed(List.of(), List.of())).when(runtime).installation();
        createSkill();
        store.upsert(new SkillRecord("custom", "", "", "llm", "", "", "", MAPS, false, 12, List.of("navigation")));
        mvc.perform(patch("/api/skills/custom/enabled").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value(containsString("amap-maps")));
        mvc.perform(get("/api/skills/custom").cookie(admin)).andExpect(jsonPath("$.enabled").value(false));
    }

    @Test
    void unavailableCatalogRejectsCapabilityChangesButAllowsOrdinaryEdits() throws Exception {
        var admin = new Cookie("skill_admin", login());
        mvc.perform(post("/api/skills").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"id":"custom","capabilities":["navigation"],"enabled":true}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(containsString("目录")));
        mvc.perform(post("/api/skills").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"id":"custom","enabled":true}
                                """))
                .andExpect(status().isOk());
        mvc.perform(put("/api/skills/custom").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(Map.of("name", "renamed", "toolsJson", tools("search")))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.name").value("renamed"))
                .andExpect(jsonPath("$.toolsJson").value(tools("search")));
    }

    @Test
    void capabilityCatalogRequiresAnAdminSession() throws Exception {
        mvc.perform(get("/api/admin/capabilities").header("X-Skill-Service-Token", "svc-secret"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/runtime").header("X-Skill-Service-Token", "svc-secret"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/capabilities").cookie(new jakarta.servlet.http.Cookie("skill_admin", login())))
                .andExpect(status().isConflict());
    }

    private String login() throws Exception {
        return mvc.perform(post("/api/admin/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"admin-secret\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getCookie("skill_admin").getValue();
    }

    @Test
    void acceptsChatScopeAndRejectsUnknownScope() throws Exception {
        String cookie = login();
        mvc.perform(post("/api/skills")
                        .cookie(new jakarta.servlet.http.Cookie("skill_admin", cookie))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"chat-skill\",\"name\":\"陪伴\",\"description\":\"闲聊\","
                                + "\"scope\":\"chat\",\"mcpUrl\":\"https://mcp.example/mcp\",\"enabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("chat"));
        store.delete("chat-skill");
        mvc.perform(post("/api/skills")
                        .cookie(new jakarta.servlet.http.Cookie("skill_admin", cookie))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"bad-scope\",\"scope\":\"both\"}"))
                .andExpect(status().isBadRequest());
    }

    private org.springframework.test.web.servlet.MvcResult createSkill() throws Exception {
        return mvc.perform(post("/api/skills")
                        .cookie(new jakarta.servlet.http.Cookie("skill_admin", login()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"amap-maps\",\"name\":\"高德地图\",\"description\":\"导航\","
                                + "\"mcpUrl\":\"https://mcp.example.com/mcp\",\"authHeader\":\"x-api-key\","
                                + "\"authValue\":\"secret-1\",\"toolsJson\":\"[]\",\"enabled\":true}"))
                .andExpect(status().isOk())
                .andReturn();
    }

    @Test
    void unauthenticatedGets401() throws Exception {
        mvc.perform(get("/api/skills")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/skills")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"id\":\"a\"}")).andExpect(status().isUnauthorized());
    }

    @Test
    void serviceTokenPullsEnabledWithRawSecret() throws Exception {
        createSkill();
        mvc.perform(get("/api/skills").param("enabled", "true")
                        .header("X-Skill-Service-Token", "svc-secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].scope").value("llm"))
                .andExpect(jsonPath("$[0].authValue").value("secret-1"))      // 网关拿明文
                .andExpect(jsonPath("$[0].enabled").value(true));
    }

    @Test
    void adminViewMasksSecret() throws Exception {
        createSkill();
        mvc.perform(get("/api/skills").cookie(new jakarta.servlet.http.Cookie("skill_admin", login())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].authValue").value("****"));         // 管理端掩码
    }

    @Test
    void updateWithBlankAuthKeepsOldValue() throws Exception {
        createSkill();
        mvc.perform(put("/api/skills/amap-maps")
                        .cookie(new jakarta.servlet.http.Cookie("skill_admin", login()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"amap-maps\",\"name\":\"高德地图2\",\"description\":\"导航2\","
                                + "\"mcpUrl\":\"https://mcp.example.com/mcp\",\"authHeader\":\"x-api-key\","
                                + "\"authValue\":\"\",\"toolsJson\":\"[]\",\"enabled\":true}"))
                .andExpect(status().isOk());
        assert "secret-1".equals(store.findById("amap-maps").authValue()) : "blank 保留旧值";
    }

    @Test
    void duplicateCreateReturns409() throws Exception {
        createSkill();
        mvc.perform(post("/api/skills")
                        .cookie(new jakarta.servlet.http.Cookie("skill_admin", login()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"amap-maps\"}"))
                .andExpect(status().isConflict());
    }

    @Test
    void patchEnabledToggles() throws Exception {
        createSkill();
        mvc.perform(patch("/api/skills/amap-maps/enabled")
                        .cookie(new jakarta.servlet.http.Cookie("skill_admin", login()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));
        mvc.perform(get("/api/skills").param("enabled", "true")
                        .header("X-Skill-Service-Token", "svc-secret"))
                .andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void deleteRemoves() throws Exception {
        createSkill();
        mvc.perform(delete("/api/skills/amap-maps")
                        .cookie(new jakarta.servlet.http.Cookie("skill_admin", login())))
                .andExpect(status().isOk());
        mvc.perform(get("/api/skills/amap-maps")
                        .cookie(new jakarta.servlet.http.Cookie("skill_admin", login())))
                .andExpect(status().isNotFound());
    }

    @Test
    void updateDeletePatchMissingIdReturns404() throws Exception {
        mvc.perform(put("/api/skills/ghost")
                        .cookie(new jakarta.servlet.http.Cookie("skill_admin", login()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"ghost\",\"name\":\"x\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/skills/ghost")
                        .cookie(new jakarta.servlet.http.Cookie("skill_admin", login())))
                .andExpect(status().isNotFound());
        mvc.perform(patch("/api/skills/ghost/enabled")
                        .cookie(new jakarta.servlet.http.Cookie("skill_admin", login()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void invalidIdRejected400() throws Exception {
        // id 正则 [a-zA-Z0-9._-]+：空格/叹号不在字符集内
        mvc.perform(post("/api/skills")
                        .cookie(new jakarta.servlet.http.Cookie("skill_admin", login()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"bad id!\",\"name\":\"x\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test void gatewayAndAdminReadViewsCannotBeSwapped() throws Exception {
        var admin = new Cookie("skill_admin", login());
        store.upsert(new SkillRecord("amap-maps", "test", "", "llm",
                "https://user:secret@example.invalid/mcp?key=value", "Authorization", "env:TEST",
                "[]", true, 1, null));
        mvc.perform(post("/api/skills/amap-maps/discover").cookie(admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"authHeader\":\"query:key\",\"authValue\":\"env:TEST\"}"))
                .andExpect(status().isConflict());
        mvc.perform(delete("/api/skills/amap-maps").header(AdminAuthInterceptor.SERVICE_TOKEN_HEADER, "svc-secret"))
                .andExpect(status().isUnauthorized());
        for (var raw : java.util.List.of("true", "1", "yes", "on")) {
            mvc.perform(get("/api/skills").param("enabled", raw).cookie(admin))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].mcpUrl").value("https://example.invalid/mcp?****"))
                    .andExpect(jsonPath("$[0].authValue").value("****"));
        }
        mvc.perform(get("/api/skills").param("enabled", "true").cookie(admin)
                .header(AdminAuthInterceptor.SERVICE_TOKEN_HEADER, "bad")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].authValue").value("****"));
        for (String path : java.util.List.of("/api/skills/platform-config", "/api/skills/runtime/revocations"))
            mvc.perform(get(path).cookie(admin)).andExpect(status().isForbidden());
        mvc.perform(get("/api/skills/amap-maps").cookie(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.mcpUrl").value("https://example.invalid/mcp?****"))
                .andExpect(jsonPath("$.authValue").value("****"));
        mvc.perform(get("/api/skills").header(AdminAuthInterceptor.SERVICE_TOKEN_HEADER, "svc-secret"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/skills").param("enabled", "true")
                        .header(AdminAuthInterceptor.SERVICE_TOKEN_HEADER, "svc-secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].mcpUrl").value("https://user:secret@example.invalid/mcp?key=value"))
                .andExpect(jsonPath("$[0].authValue").value("env:TEST"));
    }
}
