package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.StudioStore.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.Path;

class EvaluationSuiteStoreTest {
    @TempDir Path dir;
    MockMvc mvc;
    SqliteSkillStore store;
    String body = """
        {"cases":[{"caseId":"W01","input":"杭州","context":{},"history":[],"clock":"2026-12-15T00:00:00Z",
          "modelTurns":[{"choices":[{"message":{"role":"assistant","content":"带伞"}}]}],
          "fixtures":[],"assertions":{"group":"target","replyContains":["带伞"]}}]}
        """;

    @BeforeEach void init() throws Exception {
        store = new SqliteSkillStore(dir.resolve("suite.db").toString());
        store.init();
        var ctl = new StudioController(new StudioStore(store), store,null,new ConfigService(store,id->{}),"");
        mvc = MockMvcBuilders.standaloneSetup(ctl).build();
    }

    String save(String json) throws Exception {
        var result = mvc.perform(post("/api/admin/studio/suites").contentType("application/json").content(json))
                .andExpect(status().isOk()).andExpect(jsonPath("$.caseIds[0]").value("W01"))
                .andReturn().getResponse().getContentAsByteArray();
        return JSON.readTree(result).get("suiteHash").asText();
    }

    @Test void suiteRevisionIsImmutable() throws Exception {
        String first = save(body);
        assertEquals(first, save(body.replace("\"context\":{},\"history\":[]","\"history\":[],\"context\":{}")));
        assertNotEquals(first, save(body.replace("\"replyContains\":[\"带伞\"]","\"replyContains\":[\"雨伞\"]")));
        mvc.perform(get("/api/admin/studio/suites/"+first)).andExpect(status().isOk())
                .andExpect(jsonPath("$.suiteHash").value(first));
        try (var c=store.connect();var q=c.prepareStatement("select body from studio_suites where suite_hash=?")) {
            q.setString(1,first);
            assertEquals("带伞",JSON.readTree(q.executeQuery().getString(1)).get("cases").get(0)
                    .get("assertions").get("replyContains").get(0).asText());
        }
    }

    @Test void customSourceCanReplayWithoutReceivingLiveReadPermission() throws Exception {
        var custom=new SkillRecord("custom","自定义","","https://example.invalid","","",
                "[{\"name\":\"lookup\",\"enabled\":true,\"readOnly\":true}]",true,1);
        store.upsert(custom);
        var assertions=body.replace("\"replyContains\":[\"带伞\"]",
                "\"replyContains\":[\"带伞\"],\"arguments\":{\"lookup\":{\"city\":\"杭州\"}},\"calls\":{\"lookup\":1}");
        var valid=assertions.replace("\"fixtures\":[]",
                "\"fixtures\":[{\"source\":\"custom\",\"name\":\"lookup\",\"arguments\":{\"city\":\"杭州\"},\"result\":{}}]");
        assertFalse(save(valid).isEmpty());
        assertFalse(ReadOnlyToolPolicy.approved(custom,"lookup"));
        for (var invalid:java.util.List.of(valid.replace("lookup","undeclared"),valid.replace("2026-12-15","invalid"),
                valid.replace("\"lookup\":1","\"lookup\":-1"),valid.replace("\"city\":\"杭州\"",""),
                valid.replace("\"杭州\"","\"\""))) {
            mvc.perform(post("/api/admin/studio/suites").contentType("application/json").content(invalid))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.row").value(1));
        }
    }

    @Test void invalidSourceAndEmptyAssertionsIdentifyTheirRow() throws Exception {
        var row = JSON.readTree(body).get("cases").get(0);
        for(String bad:java.util.List.of(
                body.replace("\"fixtures\":[]","\"fixtures\":[{\"source\":\"missing\",\"name\":\"search\",\"arguments\":{},\"result\":1}]"),
                body.replace("\"replyContains\":[\"带伞\"]","\"replyContains\":[]"),
                body.replace("\"replyContains\"","\"replContains\""),
                "{\"cases\":["+row+","+row+"]}")) {
            mvc.perform(post("/api/admin/studio/suites").contentType("application/json").content(bad))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.row").value(bad.contains("},{\"caseId\"") ? 2 : 1));
        }
    }
}
