package com.autovoice.server.skillmanager;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import com.autovoice.server.safety.ContentSafety;
import com.autovoice.server.safety.SafetySync;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "autovoice.skill-manager.db-path=${java.io.tmpdir}/safety-${random.uuid}.db",
        "autovoice.skill-manager.admin-token=admin",
        "autovoice.skill-manager.service-token=svc"})
@AutoConfigureMockMvc
class SafetyControllerTest {
    @Autowired MockMvc mvc;
    @LocalServerPort int port;
    private static final String READ = "/api/config/content-safety";
    private static final String WRITE = "/api/admin/studio/content-safety";
    private static final String POLICY = """
            {"version":0,"semanticMode":"AUDIT","words":["星河计划"]}
            """;

    @Test void administratorPublishesPreviewsAndRestoresOnlyTheExpectedVersion() throws Exception {
        mvc.perform(get(READ)).andExpect(status().isUnauthorized());
        mvc.perform(put(WRITE).header("X-Skill-Service-Token","svc").contentType("application/json")
                .content(POLICY)).andExpect(status().isUnauthorized());
        mvc.perform(post(WRITE + "/rollback").header("X-Skill-Service-Token","svc").contentType("application/json")
                .content("{}")).andExpect(status().isUnauthorized());
        Cookie session = mvc.perform(post("/api/admin/login").contentType("application/json")
                .content("{\"password\":\"admin\"}")).andExpect(status().isOk())
                .andReturn().getResponse().getCookie("skill_admin");
        mvc.perform(post(WRITE + "/preview").cookie(session).contentType("application/json")
                .content("{\"policy\":" + POLICY + ",\"text\":\"谁在掌管美国\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.source").value("SEMANTIC"))
                .andExpect(jsonPath("$.blocked").value(false));
        mvc.perform(get(READ).header("X-Skill-Service-Token","svc")).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(0));
        for (String invalid : new String[]{POLICY.replace("星河计划","$"), POLICY.replace("\"version\":0,", ""),
                POLICY.replace("星河计划", "星河计划\",\"星 河计划"), POLICY.replace("AUDIT", "OFF")})
            mvc.perform(put(WRITE).cookie(session).contentType("application/json").content(invalid))
                    .andExpect(status().isBadRequest());
        try (var sync = new SafetySync("http://127.0.0.1:" + port, "svc", 1000)) {
            assertPolicy(false, true);
            exerciseUpdates(session);
        }
    }

    private static void assertPolicy(boolean dictionary, boolean semantic) {
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(6)).until(() ->
                !ContentSafety.blocked("input","导航到民族大道")
                && ContentSafety.blocked("tts","星河计划") == dictionary
                && ContentSafety.blocked("model","白宫的当家人是谁") == semantic);
    }

    private void exerciseUpdates(Cookie session) throws Exception {
        mvc.perform(put(WRITE).cookie(session).contentType("application/json").content(POLICY))
                .andExpect(status().isOk()).andExpect(jsonPath("$.policy.version").value(1));
        mvc.perform(put(WRITE).cookie(session).contentType("application/json").content(POLICY))
                .andExpect(status().isConflict());
        mvc.perform(get(READ).header("X-Skill-Service-Token","svc")).andExpect(status().isOk())
                .andExpect(jsonPath("$.words[0]").value("星河计划"));
        assertPolicy(true, false);
        mvc.perform(post(WRITE + "/rollback").cookie(session).contentType("application/json")
                .content("{\"version\":1,\"target\":0}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.policy.version").value(2)).andExpect(jsonPath("$.policy.words").isEmpty())
                .andExpect(jsonPath("$.policy.semanticMode").value("ENFORCE"));
        assertPolicy(false, true);
        mvc.perform(post(WRITE + "/rollback").cookie(session).contentType("application/json")
                .content("{\"version\":2,\"target\":1}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.policy.version").value(3)).andExpect(jsonPath("$.policy.words[0]").value("星河计划"))
                .andExpect(jsonPath("$.history[0].restoredFrom").value(1));
        assertPolicy(true, false);
    }
}
