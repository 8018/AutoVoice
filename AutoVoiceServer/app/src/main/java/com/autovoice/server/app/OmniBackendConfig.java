package com.autovoice.server.app;

import com.autovoice.server.navigationmodel.NavigationModelPolicy;
import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.contracts.asr.AsrProvider;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.businesscatalog.context.LocationContextEnricher;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolProvider;
import com.autovoice.server.businesscatalog.TravelGuideProvider;
import com.autovoice.server.skillmcp.ChatSystemPromptStore;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.autovoice.server.speechqwenomni.BusinessSpeechDelegate;
import com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProvider;
import com.autovoice.server.speechqwenomni.QwenOmniRealtimeChatProvider;
import com.autovoice.server.speechqwenomni.QwenOmniSpeechProvider;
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

    private OnlineSpeechProvider createOnlineSpeechProvider(AsrProvider asr,
                                                            LlmProvider businessLlm,
                                                            AppConfig.AutovoiceProperties props,
                                                            McpSkillRegistry registry,
                                                            ChatSystemPromptStore chatPromptStore,
                                                            AgentExecutionRuntime agentRuntime,
                                                            TravelGuideProvider travelGuide,
                                                            LocationContextEnricher locationEnricher,
                                                            BusinessDialogue businessDialogue) {
        var business = new ClassicOnlineSpeechProvider(
                asr, businessLlm, travelGuide == null ? TravelGuideProvider.NONE : travelGuide,
                locationEnricher == null ? LocationContextEnricher.NONE : locationEnricher, businessDialogue);
        ToolProvider chatTools = registry.requestTools("chat", List.of(QwenOmniSpeechProvider.exitChatTool()),
                QwenOmniSpeechProvider.DEFAULT_CHAT_SYSTEM_PROMPT);
        OnlineSpeechProvider qwen = QwenOmniSpeechProvider.create(NavigationModelPolicy.INSTANCE,
                props.secrets().dashscopeApiKey(), QwenOmniSpeechProvider.DEFAULT_ENDPOINT,
                QwenOmniSpeechProvider.DEFAULT_MODEL, QwenOmniSpeechProvider.DEFAULT_VOICE,
                chatTools,
                null, null, agentRuntime);
        QwenOmniRealtimeChatProvider realtime = QwenOmniRealtimeChatProvider.create(
                props.secrets().dashscopeApiKey(), props.secrets().dashscopeWorkspaceId(),
                QwenOmniRealtimeChatProvider.DEFAULT_MODEL,
                QwenOmniRealtimeChatProvider.DEFAULT_VOICE,
                () -> {
                    String configured = chatPromptStore.get();
                    return configured == null || configured.isBlank()
                            ? QwenOmniRealtimeChatProvider.DEFAULT_SYSTEM_PROMPT : configured;
                });
        return new HybridBusinessChatSpeechProvider(
                asr, BusinessSpeechDelegate.bind(business, business::completeBusinessText),
                qwen, realtime, locationEnricher);
    }

    @Bean(destroyMethod = "close")
    public OnlineSpeechProvider onlineSpeechProvider(AsrProvider asr,
                                                     LlmProvider businessLlm,
                                                     AppConfig.AutovoiceProperties props,
                                                     McpSkillRegistry registry,
                                                     ChatSystemPromptStore chatPromptStore,
                                                     AgentExecutionRuntime agentRuntime,
                                                     TravelGuideProvider travelGuide,
                                                     LocationContextEnricher locationEnricher,
                                                     BusinessDialogue businessDialogue) {
        return createOnlineSpeechProvider(asr, businessLlm, props, registry, chatPromptStore,
                agentRuntime, travelGuide, locationEnricher, businessDialogue);
    }

    public OnlineSpeechProvider onlineSpeechProvider(AsrProvider asr,
                                                     LlmProvider businessLlm,
                                                     AppConfig.AutovoiceProperties props,
                                                     McpSkillRegistry registry,
                                                     ChatSystemPromptStore chatPromptStore,
                                                     AgentExecutionRuntime agentRuntime,
                                                     TravelGuideProvider travelGuide,
                                                     LocationContextEnricher locationEnricher) {
        return createOnlineSpeechProvider(asr, businessLlm, props, registry, chatPromptStore,
                agentRuntime, travelGuide, locationEnricher, BusinessDialogue.NONE);
    }
}
