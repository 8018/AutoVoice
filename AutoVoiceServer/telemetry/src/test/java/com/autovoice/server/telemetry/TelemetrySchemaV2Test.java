package com.autovoice.server.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.autovoice.server.contracts.telemetry.TelemetryStages;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TelemetrySchemaV2Test {

    @Test
    void generatedSchemaCoversNavigationAndLanes() {
        assertEquals(2, TelemetrySchemaV2.SCHEMA_VERSION);
        assertEquals(13, TelemetrySchemaV2.NAVIGATION_OPERATIONS.size());
        assertEquals(11, TelemetrySchemaV2.NAVIGATION_OUTCOMES.size());
        assertTrue(TelemetrySchemaV2.NAVIGATION_OPERATIONS.contains("trip_request"));
        assertTrue(TelemetrySchemaV2.NAVIGATION_OUTCOMES.contains("handed_off"));
        assertEquals(6, TelemetrySchemaV2.LANE_LABELS.size());
        assertNotNull(TelemetrySchemaV2.STAGE_BY_ID.get("local_nlu"));
        assertNotNull(TelemetrySchemaV2.STAGE_BY_ID.get("local_admission_pressure"));
        assertNotNull(TelemetrySchemaV2.STAGE_BY_ID.get("llm_phase"));
        assertNotNull(TelemetrySchemaV2.STAGE_BY_ID.get("turn_finished"));
        assertNotNull(TelemetrySchemaV2.STAGE_BY_ID.get("first_feedback"));
    }

    @Test
    void legacyStageConstantsAreAllDeclaredInTheSingleSourceOfTruth() throws Exception {
        for (var field : TelemetryStages.class.getDeclaredFields()) {
            if (field.getType() != String.class) continue;
            String stage = (String) field.get(null);
            assertTrue(TelemetrySchemaV2.STAGE_IDS.contains(stage),
                    () -> "stage constant missing from schema: " + stage);
        }
    }

    @Test
    void sensitiveKeysAreRecursivelyBlockedWithoutDroppingShape() {
        Map<String, Object> payload = Map.of(
                "text", "打开车窗",
                "nested", Map.of("authorization_token", "Bearer secret",
                        "list", List.of(Map.of("passWord", "123", "ok", "visible"))));
        Map<String, Object> clean = TelemetryFields.redactSensitive(payload);
        assertEquals("打开车窗", clean.get("text"));
        @SuppressWarnings("unchecked")
        Map<String, Object> nested = (Map<String, Object>) clean.get("nested");
        assertEquals("[blocked]", nested.get("authorization_token"));
        String rendered = clean.toString();
        assertFalse(rendered.contains("Bearer secret"));
        assertFalse(rendered.contains("123"));
        assertTrue(rendered.contains("visible"));
    }

    @Test
    void v2WireRecordsNormalizeMissingFields() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var envelope = mapper.readValue("""
                {"schemaVersion":2,"deviceId":"d1","appFlavor":"open","clientHealth":null,
                 "events":[{"eventUid":"e1","turnId":"t1","stage":"vad","phase":"end",
                 "eventEpochMs":100,"deviceMonoMs":50,"payload":{"bytes":320}}]}
                """, TelemetryEnvelopeV2.class);
        assertEquals("open", envelope.appFlavor());
        assertEquals(1, envelope.events().size());
        assertEquals("client", envelope.events().getFirst().emitter());
        assertEquals(Map.of("bytes", 320), envelope.events().getFirst().payload());
    }

    @Test
    void sensitiveKeysAreDetectedCaseAndSeparatorInsensitive() {
        assertTrue(TelemetryFields.isSensitiveKey("authToken"));
        assertTrue(TelemetryFields.isSensitiveKey("api_key"));
        assertTrue(TelemetryFields.isSensitiveKey("X-API-SECRET"));
        assertTrue(TelemetryFields.isSensitiveKey("password"));
        assertFalse(TelemetryFields.isSensitiveKey("stage"));
        assertFalse(TelemetryFields.isSensitiveKey("turn"));
        assertFalse(TelemetryFields.isSensitiveKey(null));
    }
}
