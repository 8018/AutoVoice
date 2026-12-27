package com.autovoice.server.skillmanager;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.bind.annotation.*;

class ReadOnlyConnectionTest {
    @RestController
    static class Probe {
        private final SqliteSkillStore store;
        Probe(SqliteSkillStore store) { this.store = store; }

        @GetMapping("/direct") String direct() { return mutate(); }
        @RequestMapping(value = "/indirect", method = RequestMethod.GET)
        String indirect() { return store.serializedTransaction(this::mutate); }
        @GetMapping("/snapshot") String snapshot() { return store.transaction(this::mutate); }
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
        for (var request : java.util.List.of(get("/direct"), head("/direct"), get("/indirect"), get("/snapshot"))) {
            // MockMvc can exit before restoring the request when a servlet throws.
            // Do not leave the test worker in a GET context for the next Spring startup.
            var previous = RequestContextHolder.getRequestAttributes();
            try {
                var error = assertThrows(jakarta.servlet.ServletException.class, () -> mvc.perform(request));
                assertTrue(org.springframework.core.NestedExceptionUtils.getMostSpecificCause(error)
                        .getMessage().contains("SQLITE_READONLY"), error::getMessage);
            } finally {
                RequestContextHolder.setRequestAttributes(previous);
            }
            mvc.perform(get("/read")).andExpect(content().string("original"));
        }
        mvc.perform(post("/command")).andExpect(content().string("changed"));
        mvc.perform(get("/read")).andExpect(content().string("changed"));
        var failure = assertThrows(RuntimeException.class, () -> store.transaction(() -> {
            store.setSetting("guard", "forbidden");
            return null;
        }));
        assertTrue(org.springframework.core.NestedExceptionUtils.getMostSpecificCause(failure)
                .getMessage().contains("SQLITE_READONLY"));
        assertEquals("changed", store.getSetting("guard").orElseThrow());
        store.setSetting("guard", "outside-request");
        assertEquals("outside-request", store.getSetting("guard").orElseThrow());
    }
}
