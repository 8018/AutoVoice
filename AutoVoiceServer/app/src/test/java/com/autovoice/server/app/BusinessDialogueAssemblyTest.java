package com.autovoice.server.app;
import com.autovoice.server.contracts.asr.AsrProvider;
import com.autovoice.server.contracts.dialogue.TtsProvider;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;

import com.autovoice.server.businesscatalog.NavigationRoutePreview;
import com.autovoice.server.businesscatalog.context.LocationContextEnricher;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.OnlineTextProvider;
import com.autovoice.server.businessdialogue.BusinessDomainPolicy;

import com.autovoice.server.businesscatalog.TravelGuideProvider;

import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder;
import com.autovoice.server.nlu.*;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.skillmcp.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.Bean;
import org.springframework.web.socket.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BusinessDialogueAssemblyTest {
    final AgentExecutionRuntime runtime=new AgentExecutionRuntime();
    final McpSkillRegistry registry=mock(McpSkillRegistry.class);
    final BusinessBackendConfig config=new BusinessBackendConfig();
    @AfterEach void close(){runtime.close();}
    @Test void navigationIsNotInstalledAsABusinessDialogue() {
        assertSame(BusinessDialogue.NONE, config.businessDialogue(true,List.of()));
        var policy = mock(BusinessDomainPolicy.class);
        assertSame(BusinessDialogue.NONE, config.businessDialogue(false,List.of(policy)));
        when(policy.domain()).thenReturn("weather");
        assertTrue(config.businessDialogue(true,List.of(policy)).available());
        verifyNoInteractions(registry);
    }

    @Test void selectedSpeechVariantActuallyUsesInjectedBusinessPort() throws Exception {
        var dialogue = mock(BusinessDialogue.class);
        when(dialogue.complete(any(),eq("查询天气"),any()))
                .thenReturn(CompletableFuture.completedFuture(Reply.ofText("天气服务")));
        var provider = createProvider(dialogue);
        try {
            var context = new SessionContext("provider","zh-CN",Map.of());
            var result = ((OnlineTextProvider)provider).processText("查询天气",context,"u1").join();
            assertEquals("天气服务",result.reply().text());
            verify(dialogue).complete(any(),eq("查询天气"),any());
        } finally {
            if (provider instanceof AutoCloseable closeable) closeable.close();
        }
    }

    @Test void gatewayAssemblyNegotiatesInjectedBusinessService() throws Exception {
        var dialogue=mock(BusinessDialogue.class); when(dialogue.available()).thenReturn(true); when(dialogue.connect(any(),any())).thenAnswer(call->call.getArgument(0));
        var online=createProvider(dialogue);var messages=new LinkedBlockingQueue<String>();
        var session=mock(WebSocketSession.class);when(session.getId()).thenReturn("assembly-ws");when(session.isOpen()).thenReturn(true);when(session.getAttributes()).thenReturn(new ConcurrentHashMap<>());
        doAnswer(call->{if(call.getArgument(0) instanceof TextMessage text)messages.add(text.getPayload());return null;}).when(session).sendMessage(any());
        var handler=new AppConfig().voiceGatewayHandler(online,mock(TtsProvider.class),NluService.NONE,new SessionRegistry(),properties(),NoopTelemetryRecorder.INSTANCE,NavigationRoutePreview.NONE,dialogue);
        try {
            handler.afterConnectionEstablished(session);
            handler.handleMessage(session,new TextMessage("{\"type\":\"hello\",\"payload\":{\"client\":\"assembly\",\"protocolVersion\":\"1.0\",\"capabilities\":[\"business_dialogue_v1\"]}}"));
            var first = messages.poll(7, TimeUnit.SECONDS);
            assertNotNull(first, "Timed out waiting for ready");
            var frame = new ObjectMapper().readTree(first);
            assertEquals("ready", frame.path("type").asText(), first);
            assertTrue(frame.path("payload").path("capabilities").toString().contains(BusinessDialogue.CAPABILITY));
        } finally {handler.close();if(online instanceof AutoCloseable closeable)closeable.close();}
    }
    OnlineSpeechProvider createProvider(BusinessDialogue dialogue) throws Exception {
        Class<?> type;try{type=Class.forName("com.autovoice.server.app.OmniBackendConfig");}catch(ClassNotFoundException absent){type=Class.forName("com.autovoice.server.app.ClassicBackendConfig");}
        var factory=Arrays.stream(type.getMethods()).filter(method->method.isAnnotationPresent(Bean.class)&&method.getName().equals("onlineSpeechProvider")).findFirst().orElseThrow();
        Map<Class<?>,Object> values=new HashMap<>();values.put(OkHttpClient.class,new OkHttpClient());values.put(AsrProvider.class,(AsrProvider)(pcm,ctx)->"帮我导航");
        values.put(LlmProvider.class,(LlmProvider)(text,ctx)->CompletableFuture.completedFuture(Reply.ofText("legacy fallback")));
        values.put(AppConfig.AutovoiceProperties.class,properties());values.put(McpSkillRegistry.class,registry);values.put(ChatSystemPromptStore.class,new ChatSystemPromptStore());values.put(AgentExecutionRuntime.class,runtime);values.put(TravelGuideProvider.class,TravelGuideProvider.NONE);values.put(LocationContextEnricher.class,LocationContextEnricher.NONE);values.put(BusinessDialogue.class,dialogue);
        Object[] args=Arrays.stream(factory.getParameterTypes()).map(values::get).toArray();return (OnlineSpeechProvider)factory.invoke(type.getConstructor().newInstance(),args);
    }
    static AppConfig.AutovoiceProperties properties(){return new AppConfig.AutovoiceProperties(new AppConfig.AutovoiceProperties.Arbitration(1000,10),new AppConfig.AutovoiceProperties.Providers("deepseek","iflytek","aliyun"),new AppConfig.AutovoiceProperties.Secrets("","","","","","","","",""),new AppConfig.AutovoiceProperties.Nlu("",100),null,null,null);}
}
