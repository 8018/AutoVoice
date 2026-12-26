package com.autovoice.server.skillmanager;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;

class ReadOnlyConnectionTest {
    @RestController
    static class Probe {
        private final SqliteSkillStore store;
        Probe(SqliteSkillStore store) { this.store = store; }

        @GetMapping("/direct") String direct() { return mutate(); }
        @RequestMapping(value = "/indirect", method = RequestMethod.GET)
        String indirect() { return store.transaction(this::mutate); }
        @PostMapping("/command") String mutate() {
            store.setSetting("guard", "changed");
            return "changed";
        }
        @GetMapping("/read") String read() { return store.getSetting("guard").orElseThrow(); }
    }

    @Test void sqliteRefusesWritesEvenThroughADelegatedTransaction(@TempDir Path dir) throws Exception {
        var props = new SkillProperties(dir.resolve("db").toString(), "admin", "", "", 5000);
        var store = new WebMvcConfig(props).sqliteSkillStore(props);
        store.setSetting("guard", "original");
        var mvc = MockMvcBuilders.standaloneSetup(new Probe(store)).build();
        for (var request : java.util.List.of(get("/direct"), head("/direct"), get("/indirect"))) {
            var error = assertThrows(jakarta.servlet.ServletException.class, () -> mvc.perform(request));
            assertTrue(org.springframework.core.NestedExceptionUtils.getMostSpecificCause(error)
                    .getMessage().contains("SQLITE_READONLY"), error::getMessage);
            mvc.perform(get("/read")).andExpect(content().string("original"));
        }
        mvc.perform(post("/command")).andExpect(content().string("changed"));
        mvc.perform(get("/read")).andExpect(content().string("changed"));
    }
}
