package com.autovoice.server.app;

import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.businessdialogue.BusinessDialogueService;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder;
import com.autovoice.server.navigation.NavigationBusinessPolicy;
import com.autovoice.server.offlinecommand.*;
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
    @Test void directNavigationSearchUsesRequestTrace() {
        var dialogue = config.businessDialogue(true,registry,runtime);
        var ctx = dialogue.connect(new SessionContext("trace","zh-CN",Map.of("requestId","trace-request")),"connection");
        dialogue.complete(ctx,"导航去东湖",(c,t)->{throw new AssertionError("unexpected fallback");}).join();
        verify(registry).callToolWithTrace(eq("resolve_navigation"),contains("东湖"),any(NavigationTrace.class));
    }
    @Test void serviceIsDisabledByDefaultAndEnabledAssemblyUsesActualRuntime() {
        assertSame(BusinessDialogue.NONE,config.businessDialogue(false,registry,runtime));
        var enabled=config.businessDialogue(true,registry,runtime);assertTrue(enabled.available());
        var ctx=enabled.connect(new SessionContext("assembly","zh-CN",Map.of()),"connection");
        var reply=enabled.complete(ctx,"帮我导航",(c,t)->{throw new AssertionError("missing slot must not call model");}).join();
        assertInstanceOf(DialogueProposal.AskInfo.class,reply.dialogue().directive());
    }
    @Test void selectedSpeechVariantActuallyUsesInjectedBusinessPort() throws Exception {
        var dialogue=new BusinessDialogueService(List.of(new NavigationBusinessPolicy(json->{throw new AssertionError("slot missing");})));
        var provider=createProvider(dialogue);
        try {
            var context=dialogue.connect(new SessionContext("provider","zh-CN",Map.of()),"provider-connection");
            var result=((OnlineTextProvider)provider).processText("帮我导航",context,"u1").join();
            assertEquals("dialogue",result.reply().kind());assertInstanceOf(DialogueProposal.AskInfo.class,result.reply().dialogue().directive());assertEquals("",result.asrText());
        } finally {if(provider instanceof AutoCloseable closeable)closeable.close();}
    }
    @Test void gatewayAssemblyNegotiatesInjectedBusinessService() throws Exception {
        var dialogue=new BusinessDialogueService(List.of(new NavigationBusinessPolicy(json->{throw new AssertionError("no search during hello");})));
        var online=createProvider(dialogue);var messages=new ArrayList<String>();
        var session=mock(WebSocketSession.class);when(session.getId()).thenReturn("assembly-ws");when(session.isOpen()).thenReturn(true);when(session.getAttributes()).thenReturn(new ConcurrentHashMap<>());
        doAnswer(call->{if(call.getArgument(0) instanceof TextMessage text)messages.add(text.getPayload());return null;}).when(session).sendMessage(any());
        var handler=new AppConfig().voiceGatewayHandler(online,mock(TtsProvider.class),new OfflineCommandService(new NoopOfflineCommandProvider()),new SessionRegistry(),properties(),NoopTelemetryRecorder.INSTANCE,NavigationDialog.NONE,NavigationRoutePreview.NONE,dialogue);
        try {
            handler.afterConnectionEstablished(session);
            handler.handleMessage(session,new TextMessage("{\"type\":\"hello\",\"payload\":{\"client\":\"assembly\",\"protocolVersion\":\"1.0\",\"capabilities\":[\"business_dialogue_v1\"]}}"));
            var json=new ObjectMapper();assertTrue(messages.stream().map(text->{try{return json.readTree(text);}catch(Exception ex){throw new RuntimeException(ex);}}).anyMatch(node->"ready".equals(node.path("type").asText())&&node.path("payload").path("capabilities").toString().contains(BusinessDialogue.CAPABILITY)));
        } finally {handler.close();if(online instanceof AutoCloseable closeable)closeable.close();}
    }
    OnlineSpeechProvider createProvider(BusinessDialogue dialogue) throws Exception {
        Class<?> type;try{type=Class.forName("com.autovoice.server.app.OmniBackendConfig");}catch(ClassNotFoundException absent){type=Class.forName("com.autovoice.server.app.ClassicBackendConfig");}
        var factory=Arrays.stream(type.getMethods()).filter(method->method.isAnnotationPresent(Bean.class)&&method.getName().equals("onlineSpeechProvider")).findFirst().orElseThrow();
        Map<Class<?>,Object> values=new HashMap<>();values.put(OkHttpClient.class,new OkHttpClient());values.put(AsrProvider.class,(AsrProvider)(pcm,ctx)->"帮我导航");
        values.put(LlmProvider.class,(LlmProvider)(text,ctx)->CompletableFuture.completedFuture(Reply.ofText("legacy fallback")));
        values.put(AppConfig.AutovoiceProperties.class,properties());values.put(McpSkillRegistry.class,registry);values.put(ChatSystemPromptStore.class,new ChatSystemPromptStore());values.put(NavigationDialog.class,NavigationDialog.NONE);values.put(AgentExecutionRuntime.class,runtime);values.put(TravelGuideProvider.class,TravelGuideProvider.NONE);values.put(LocationContextEnricher.class,LocationContextEnricher.NONE);values.put(BusinessDialogue.class,dialogue);
        Object[] args=Arrays.stream(factory.getParameterTypes()).map(values::get).toArray();return (OnlineSpeechProvider)factory.invoke(type.getConstructor().newInstance(),args);
    }
    static AppConfig.AutovoiceProperties properties(){return new AppConfig.AutovoiceProperties(new AppConfig.AutovoiceProperties.Arbitration(1000,10),new AppConfig.AutovoiceProperties.Providers("deepseek","iflytek","aliyun"),new AppConfig.AutovoiceProperties.Secrets("","","","","","","","",""),new AppConfig.AutovoiceProperties.Offline(false,100,1,null),null,null,null);}
}
