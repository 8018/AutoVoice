package com.autovoice.server.telemetry;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(classes=TelemetryConfigTest.ConfigTestApp.class,properties={
        "autovoice.telemetry.db-path=${java.io.tmpdir}/voice-quality-${random.uuid}.db",
        "autovoice.telemetry.quality-restricted=true",
        "autovoice.telemetry.quality-enabled=true",
        "server.port=8090", "autovoice.telemetry.quality-asr=true",
        "autovoice.telemetry.transcript-capture-enabled=true",
        "autovoice.telemetry.access-token=writer","autovoice.telemetry.admin-token=reader"})
@AutoConfigureMockMvc
class QualityControllerTest {
    @Autowired MockMvc mvc;
    @Autowired TelemetryService telemetry;

    @Test void managementListAndDetailShowTheSameTranscriptButRawEventsRemainRedacted() throws Exception {
        String id = "asr-test";
        var event = new com.autovoice.server.contracts.telemetry.TelemetryEvent("cloud_asr", 1050, "info",
                java.util.Map.of("text", "[redacted]"));
        telemetry.recordRecognition(id, event, "东湖前先去示例广场");
        telemetry.recordDeviceRound(new TelemetryService.DeviceRoundPayload(id, "session", "ASR",
                "button", 1000L, 2000L, java.util.List.of()));
        telemetry.queryRound(id);
        String window = "?device=ASR&from=999&to=2001";
        var response = mvc.perform(get(BASE+"summary"+window).header(TOKEN, "reader"))
                .andExpect(status().isOk()).andReturn().getResponse();
        String key = new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.getContentAsByteArray())
                .get("snapshot").asText();
        String query = window + "&snapshot=" + key;
        mvc.perform(get(BASE+"rounds"+query).header(TOKEN, "writer")).andExpect(status().isUnauthorized());
        mvc.perform(get(BASE+"rounds"+query).header(TOKEN, "reader")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].asrCloud").value("东湖前先去示例广场"));
        mvc.perform(get(BASE+"rounds/"+id+query).header(TOKEN, "reader")).andExpect(status().isOk())
                .andExpect(jsonPath("$.fact.asrCloud").value("东湖前先去示例广场"))
                .andExpect(jsonPath("$.events[0].payload.text").value("[redacted]"));
    }
    static final String BASE = "/api/telemetry/quality/";
    static final String TOKEN = "X-Telemetry-Token";

    @Test void allManagementRoutesRequireLocalTransportButDevicesCanUpload() throws Exception {
        for (String path : new String[]{BASE+"summary?from=1&to=2",BASE+"rounds",BASE+"rounds/test",
                "/telemetry/","/telemetry/index.html","/api/telemetry/stream","/api/telemetry/audio/a.wav",
                "/api/telemetry/navigation/stats","/api/telemetry/rounds","/api/telemetry/rounds/A"}) {
            mvc.perform(get(path).with(r->{r.setRemoteAddr("192.0.2.21");return r;})
                    .header("X-Forwarded-For","127.0.0.1").header(TOKEN,"reader"))
                    .andExpect(status().isNotFound()).andExpect(header().string("Cache-Control","no-store"));
        }
        mvc.perform(post("/api/telemetry/audio/diagnostic?deviceId=test")
                .with(r->{r.setRemoteAddr("192.0.2.21");return r;}).header(TOKEN,"writer"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/telemetry/round").contentType("application/json")
                .content("{\"utteranceId\":\"A\",\"source\":\"button\",\"events\":[]}")
                .with(r->{r.setRemoteAddr("192.0.2.21");return r;}).header(TOKEN,"writer"))
                .andExpect(status().isOk());
    }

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
