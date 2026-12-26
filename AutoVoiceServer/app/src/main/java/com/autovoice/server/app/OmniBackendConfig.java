package com.autovoice.server.app;

import com.autovoice.server.navigationmodel.NavigationModelPolicy;
import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.contracts.AsrProvider;
import com.autovoice.server.contracts.BusinessDialogue;
import com.autovoice.server.contracts.LlmProvider;
import com.autovoice.server.businesscatalog.context.LocationContextEnricher;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.contracts.ToolExecutor.ToolProvider;
import com.autovoice.server.businesscatalog.TravelGuideProvider;
import com.autovoice.server.skillmcp.ChatSystemPromptStore;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProvider;
import com.autovoice.server.speechqwenomni.QwenOmniRealtimeChatProvider;
import com.autovoice.server.speechqwenomni.QwenOmniSpeechProvider;
import okhttp3.OkHttpClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/** Omni 混合后端配置：autovoice.speech.backend=omni 时启用，在共享业务链外叠加隔离的 Qwen 闲聊能力。 */
@Configuration
@ConditionalOnProperty(name = "autovoice.speech.backend", havingValue = "omni")
public class OmniBackendConfig {

    @org.springframework.beans.factory.annotation.Autowired
    void validateRealtimeFlag(@org.springframework.beans.factory.annotation.Value(
            "${autovoice.chat.realtime.enabled:false}") boolean enabled) {
        if (enabled) throw new IllegalStateException("autovoice.chat.realtime.enabled conflicts with omni backend");
    }

    private OnlineSpeechProvider createOnlineSpeechProvider(OkHttpClient client, AsrProvider asr,
                                                            LlmProvider businessLlm,
                                                            AppConfig.AutovoiceProperties props,
                                                            McpSkillRegistry registry,
                                                            ChatSystemPromptStore chatPromptStore,
                                                            AgentExecutionRuntime agentRuntime,
                                                            TravelGuideProvider travelGuide,
                                                            LocationContextEnricher locationEnricher,
                                                            BusinessDialogue businessDialogue) {
        ToolProvider chatTools = registry.requestTools("chat", List.of(QwenOmniSpeechProvider.exitChatTool()),
                QwenOmniSpeechProvider.DEFAULT_CHAT_SYSTEM_PROMPT);
        OnlineSpeechProvider qwen = new QwenOmniSpeechProvider(NavigationModelPolicy.INSTANCE, client,
                props.secrets().dashscopeApiKey(), QwenOmniSpeechProvider.DEFAULT_ENDPOINT,
                QwenOmniSpeechProvider.DEFAULT_MODEL, QwenOmniSpeechProvider.DEFAULT_VOICE,
                chatTools,
                null, null, agentRuntime);
        QwenOmniRealtimeChatProvider realtime = new QwenOmniRealtimeChatProvider(
                client, props.secrets().dashscopeApiKey(), props.secrets().dashscopeWorkspaceId(),
                QwenOmniRealtimeChatProvider.DEFAULT_MODEL,
                QwenOmniRealtimeChatProvider.DEFAULT_VOICE,
                () -> {
                    String configured = chatPromptStore.get();
                    return configured == null || configured.isBlank()
                            ? QwenOmniRealtimeChatProvider.DEFAULT_SYSTEM_PROMPT : configured;
                });
        return new HybridBusinessChatSpeechProvider(
                asr, businessLlm, qwen, realtime, travelGuide, locationEnricher, businessDialogue);
    }

    @Bean(destroyMethod = "close")
    public OnlineSpeechProvider onlineSpeechProvider(OkHttpClient client, AsrProvider asr,
                                                     LlmProvider businessLlm,
                                                     AppConfig.AutovoiceProperties props,
                                                     McpSkillRegistry registry,
                                                     ChatSystemPromptStore chatPromptStore,
                                                     AgentExecutionRuntime agentRuntime,
                                                     TravelGuideProvider travelGuide,
                                                     LocationContextEnricher locationEnricher,
                                                     BusinessDialogue businessDialogue) {
        return createOnlineSpeechProvider(client, asr, businessLlm, props, registry, chatPromptStore,
                agentRuntime, travelGuide, locationEnricher, businessDialogue);
    }

    public OnlineSpeechProvider onlineSpeechProvider(OkHttpClient client, AsrProvider asr,
                                                     LlmProvider businessLlm,
                                                     AppConfig.AutovoiceProperties props,
                                                     McpSkillRegistry registry,
                                                     ChatSystemPromptStore chatPromptStore,
                                                     AgentExecutionRuntime agentRuntime,
                                                     TravelGuideProvider travelGuide,
                                                     LocationContextEnricher locationEnricher) {
        return createOnlineSpeechProvider(client, asr, businessLlm, props, registry, chatPromptStore,
                agentRuntime, travelGuide, locationEnricher, BusinessDialogue.NONE);
    }
}
