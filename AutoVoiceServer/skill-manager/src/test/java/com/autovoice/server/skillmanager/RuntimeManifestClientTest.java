package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.*;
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
                List.of(new RuntimeManifest.Source("test",42,"llm",null,tools,true,false)),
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
