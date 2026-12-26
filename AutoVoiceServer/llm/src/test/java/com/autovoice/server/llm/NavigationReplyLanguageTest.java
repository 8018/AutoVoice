package com.autovoice.server.llm;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.contracts.tools.FunctionTool;

import com.autovoice.server.navigationmodel.NavigationModelPolicy;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class NavigationReplyLanguageTest {
    @Test void absentAndNonChineseContextsKeepExistingProviderCompatibility() throws Exception {
        for(SessionContext context:Arrays.asList(null,new SessionContext("public","en",Map.of()))) {
            try(var server=new MockWebServer();var provider=new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, new TestModelTransport(new OkHttpClient()),"test",server.url("/").toString(),
                    NoopTelemetryRecorder.INSTANCE,()->List.of(new FunctionTool("resolve_navigation","resolve","{}",ToolExecutionTraits.INDEPENDENT_QUERY)),
                    3000,(name,args)->"{}",()->"You are a navigation assistant.")) {
                server.enqueue(new MockResponse().setBody("{\"choices\":[{\"message\":{\"content\":\"Which city?\"}}]}"));
                assertEquals("Which city?",provider.chat("Find a museum",context,"public-language").get(4,TimeUnit.SECONDS).text());
                String body=server.takeRequest().getBody().readUtf8();
                assertFalse(body.contains("澄清、拒绝、错误提示和普通回复均使用简体中文"));
            }
        }
    }
    @Test void chineseNavigationSessionPinsClarificationLanguageEvenWithPlatformPrompt() throws Exception {
        for(String language:List.of("zh","zh-CN","zh-Hans")) {
            try(var server=new MockWebServer();var provider=new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, new TestModelTransport(new OkHttpClient()),"test",server.url("/").toString(),
                    NoopTelemetryRecorder.INSTANCE,()->List.of(new FunctionTool("resolve_navigation","resolve","{}",ToolExecutionTraits.INDEPENDENT_QUERY)),
                    3000,(name,args)->"{}",()->"You are a navigation assistant.")) {
                server.enqueue(new MockResponse().setBody("{\"choices\":[{\"message\":{\"content\":\"请问您在哪个城市？\"}}]}"));
                var reply=provider.chat("找附近的博物馆",new SessionContext("public",language,Map.of()),"public-language").get(4,TimeUnit.SECONDS);
                assertNull(reply.intent());
                var request=new ObjectMapper().readTree(server.takeRequest().getBody().readUtf8());
                String system=request.path("messages").get(0).path("content").asText();
                assertTrue(system.contains("澄清、拒绝、错误提示和普通回复均使用简体中文"));
                assertEquals(1,server.getRequestCount(),"language policy must not add a translation call");
            }
        }
    }
}
