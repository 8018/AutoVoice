package com.autovoice.server.skillmanager;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.contracts.tools.FunctionTool;

import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.skill.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RuntimeManifestClientTest {
    @TempDir Path temp;
    private final ObjectMapper json = new ObjectMapper();
    private RuntimeManifest manifest(String id, String prompt, List<String> names) {
        var tools=names.stream().map(n -> new FunctionTool(n,n,"{}",ToolExecutionTraits.INDEPENDENT_QUERY)).toList();
        return RuntimeManifest.create(id,"a".repeat(40),1,123,"ok",prompt,
                List.of(new RuntimeManifest.Source("test",42,"llm",null,tools,true)),
                List.of(),List.of(),"amap",Map.of("detailLimit",5),"deepseek-flash");
    }
    private SqliteSkillStore configured() {
        var store = new SqliteSkillStore(temp.resolve("runtime.db").toString());
        store.init();
        store.upsert(new SkillRecord("test","test","","llm","https://fixture.invalid","","","[]",true,42));
        store.setSetting("system_prompt","A");
        return store;
    }

    @Test void savedDoesNotMeanActive() throws Exception {
        var store = configured();
        var first = manifest("one","A",List.of("date"));
        var second = manifest("two","B",List.of("date"));
        try (var one = new MockWebServer(); var two = new MockWebServer()) {
            one.start(); two.start();
            var client = new RuntimeManifestClient(store, "secret",
                    Map.of("one",one.url("/").toString(),"two",two.url("/").toString()));
            for (String prompt : List.of("A","A","A","B")) {
                one.enqueue(new MockResponse().setBody(json.writeValueAsString(first.withPrompt(prompt))));
                two.enqueue(new MockResponse().setBody(json.writeValueAsString(second.withPrompt(prompt))));
            }
            assertEquals(first,client.verified());
            assertEquals("secret",one.takeRequest().getHeader("X-Skill-Service-Token"));
            store.setSetting("system_prompt","B");
            assertEquals("pending",client.status().state());
            assertThrows(ResponseStatusException.class,client::verified);
            assertEquals("active",client.status().state());
            one.enqueue(new MockResponse().setBody(json.writeValueAsString(first)));
            two.enqueue(new MockResponse().setBody(json.writeValueAsString(second)));
            assertEquals("partial",client.status().state());
            one.enqueue(new MockResponse().setResponseCode(503));
            two.enqueue(new MockResponse().setResponseCode(503));
            assertEquals("unverified",client.status().state());
        }
    }

    @Test void legacyReceiptIsInspectableButCannotBeReleasedOrComparedAsCurrent() throws Exception {
        var fixture = Objects.requireNonNull(getClass().getResourceAsStream("/runtime-manifest-v1.json"));
        String jsonV1;
        try (fixture) { jsonV1 = new String(fixture.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8); }
        try (var server = new MockWebServer()) {
            server.start();
            var client = new RuntimeManifestClient(configured(),"secret",Map.of("one",server.url("/").toString()));
            for (int i=0; i<4; i++) server.enqueue(new MockResponse().setBody(jsonV1));
            var old = client.fetch("one");
            assertEquals("6677053399515dd309ee4f42c7889056524e690b8dba21fea1a6225180c33a33", old.contentHash());
            assertEquals(1,old.schemaVersion());
            assertEquals(List.of("navigation.route-preview"),old.sources().getFirst().features());
            var current = RuntimeManifest.create(old.instanceId(), old.buildSha(), old.snapshotVersion(),
                    old.publishedAt(), old.lastRefreshStatus(), "A", old.sources(), old.capabilities(),
                    old.bindings(), old.searchProvider(), old.policy(), old.model());
            assertEquals(old.promptHash(),current.promptHash());
            assertEquals(old.policyHash(),current.policyHash());
            assertEquals(old.modelHash(),current.modelHash());
            assertNotEquals(old.catalogHash(),current.catalogHash());
            assertNotEquals(old.contentHash(),current.contentHash());
            assertTrue(current.validHashes("A"));
            assertFalse(old.validHashes("A"));
            assertThrows(IllegalStateException.class,() -> old.withPrompt("A"));
            var status = client.status();
            assertEquals("unverified",status.state());
            assertEquals("legacy_manifest",status.instances().getFirst().reason());
            assertThrows(ResponseStatusException.class,client::verified);
            assertThrows(ResponseStatusException.class,client::installation);
            server.enqueue(new MockResponse().setBody(jsonV1.replace("true","false")));
            assertThrows(ResponseStatusException.class,() -> client.fetch("one"));
        }
    }

    @Test void v2UsesCanonicalFeaturesAndRejectsUntrustedOrInconsistentDigests() throws Exception {
        var a = new RuntimeManifest.Source("test",42,"llm",null,List.of(),true,List.of("b.policy","a.search"));
        var b = new RuntimeManifest.Source("test",42,"llm",null,List.of(),true,List.of("a.search","b.policy"));
        assertEquals(a,b);
        assertThrows(IllegalArgumentException.class,
                () -> new RuntimeManifest.Source("test",42,"llm",null,List.of(),true,List.of("a","a")));
        var current = manifest("one","A",List.of());
        assertEquals(RuntimeManifest.SCHEMA_VERSION,current.schemaVersion());
        assertTrue(current.intact());
        var wire = json.valueToTree(current);
        assertFalse(wire.toString().contains("amapRest"));
        try (var server = new MockWebServer()) {
            server.start();
            var client = new RuntimeManifestClient(configured(),"secret",Map.of("one",server.url("/").toString()));
            ((com.fasterxml.jackson.databind.node.ArrayNode)wire.at("/sources/0/features")).add("other.feature");
            server.enqueue(new MockResponse().setBody(wire.toString()));
            assertThrows(ResponseStatusException.class,() -> client.fetch("one"));
            var unknown = (com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(current);
            server.enqueue(new MockResponse().setBody(unknown.put("schemaVersion",7).toString()));
            assertThrows(ResponseStatusException.class,() -> client.fetch("one"));
        }
    }

    @Test void manifestIsComparableAndPrivate() {
        var a=manifest("one","A",List.of("a","b"));
        var b=manifest("two","A",List.of("a","b"));
        assertEquals(a.contentHash(),b.contentHash());
        assertNotEquals(b.contentHash(),manifest("one","A",List.of("b","a")).contentHash());
        assertFalse(a.validHashes("B"));
        assertTrue(a.withPrompt("B").validHashes("B"));
        assertNotEquals(a.contentHash(),a.withPrompt("B").contentHash());
        assertEquals("unverified",new RuntimeManifestClient(configured(),"",Map.of()).status().state());
    }
}
