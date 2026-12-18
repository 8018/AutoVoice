package com.autovoice.server.safety;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SafetySyncTest {
    @Test void validatesBeforeSwapAndNeverFallsBackOnFailedRefresh() throws Exception {
        try (var http = new MockWebServer()) {
            http.start();
            http.enqueue(new MockResponse().setResponseCode(503));
            try (var sync = new SafetySync(http.url("/").toString(), "svc", 60000)) {
                assertTrue(ContentSafety.blocked("input","正常文本"));
                assertFalse(ContentSafety.blocked("tts", ContentSafety.REFUSAL));
                var request = http.takeRequest();
                assertEquals("svc", request.getHeader("X-Skill-Service-Token"));
                assertEquals("/api/config/content-safety", request.getPath());

                http.enqueue(policy(3, "AUDIT", "星河计划"));
                assertTrue(sync.refresh());
                assertFalse(ContentSafety.blocked("input", "白宫谁在当家"));
                assertTrue(ContentSafety.blocked("tts", "星 河计划"));
                assertFalse(ContentSafety.blocked("tts", "正常文本"));
                assertTrue(ContentSafety.blocked("model", "政治"));
                for (var bad : new MockResponse[]{policy(2,"ENFORCE","过期词"), policy(3,"AUDIT","篡改词"),
                        policy(4,"AUDIT","!"), new MockResponse().setBody("{}"),
                        new MockResponse().setResponseCode(302).addHeader("Location", "/elsewhere")}) {
                    http.enqueue(bad);
                    assertFalse(sync.refresh());
                    assertTrue(ContentSafety.blocked("tool-result","星河计划"));
                }
                http.enqueue(policy(5, "ENFORCE", "新内容"));
                assertTrue(sync.refresh());
                assertTrue(ContentSafety.blocked("display", "新内容"));
                assertFalse(ContentSafety.blocked("input", "星河计划"));
                assertTrue(ContentSafety.blocked("input", "白宫谁在当家"));
                assertEquals(8, http.getRequestCount());
            }
            assertFalse(ContentSafety.blocked("input", "新内容"));
        }
    }

    private static MockResponse policy(int version, String mode, String word) {
        return new MockResponse().setBody("""
                {"version":%d,"semanticMode":"%s","words":["%s"]}
                """.formatted(version, mode, word));
    }
}
