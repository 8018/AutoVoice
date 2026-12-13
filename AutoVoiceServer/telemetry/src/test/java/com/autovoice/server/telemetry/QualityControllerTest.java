package com.autovoice.server.telemetry;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(classes=TelemetryConfigTest.ConfigTestApp.class,properties={
        "autovoice.telemetry.db-path=${java.io.tmpdir}/voice-quality-${random.uuid}.db",
        "autovoice.telemetry.quality-enabled=true",
        "autovoice.telemetry.access-token=writer","autovoice.telemetry.admin-token=reader"})
@AutoConfigureMockMvc
class QualityControllerTest {
    @Autowired MockMvc mvc;
    static final String BASE = "/api/telemetry/quality/";
    static final String TOKEN = "X-Telemetry-Token";

    @Test void authAndWindow() throws Exception {
        String url = BASE+"summary?from=1&to=2";
        mvc.perform(get(BASE+"summary?from=1").header(TOKEN,"reader"))
                .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
        mvc.perform(get(BASE+"summary?from=no&to=2").header(TOKEN,"reader"))
                .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
        mvc.perform(get(url)).andExpect(status().isUnauthorized());
        mvc.perform(get(url).header(TOKEN,"writer")).andExpect(status().isUnauthorized());
        mvc.perform(get(url).header(TOKEN,"reader")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store")).andExpect(jsonPath("$.total").value(0))
                .andExpect(jsonPath("$.span.p95Ms").doesNotExist());
        for (String bad : new String[]{"summary?from=-1&to=2","summary?from=1&to=604800002",
                "summary?from=2&to=2","rounds?from=1&to=2","rounds?from=1&to=2&snapshot=x&primary=x",
                "rounds?from=1&to=2&snapshot=x&page=0"}) {
            mvc.perform(get(BASE+bad).header(TOKEN,"reader")).andExpect(status().isBadRequest());
        }
        mvc.perform(get(BASE+"rounds?from=1&to=2&snapshot=x").header(TOKEN,"reader")).andExpect(status().isConflict());
        mvc.perform(get(BASE+"rounds/X?from=1&to=2&snapshot=x").header(TOKEN,"reader")).andExpect(status().isNotFound());
    }
}
