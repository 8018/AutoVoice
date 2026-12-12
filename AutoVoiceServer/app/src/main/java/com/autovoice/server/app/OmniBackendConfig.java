package com.autovoice.server.app;

import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.contracts.AsrProvider;
import com.autovoice.server.contracts.BusinessDialogue;
import com.autovoice.server.contracts.FunctionTool;
import com.autovoice.server.contracts.LlmProvider;
import com.autovoice.server.contracts.LocationContextEnricher;
import com.autovoice.server.contracts.NavigationDialog;
import com.autovoice.server.contracts.OnlineSpeechProvider;
import com.autovoice.server.contracts.ToolProvider;
import com.autovoice.server.contracts.TravelGuideProvider;
import com.autovoice.server.skillmcp.ChatSystemPromptStore;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import com.autovoice.server.skillmcp.McpToolExecutor;
import com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProvider;
import com.autovoice.server.speechqwenomni.QwenOmniRealtimeChatProvider;
import com.autovoice.server.speechqwenomni.QwenOmniSpeechProvider;
import okhttp3.OkHttpClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

/** Omni 混合后端配置：autovoice.speech.backend=omni 时启用，在共享业务链外叠加隔离的 Qwen 闲聊能力。 */
@Configuration
@ConditionalOnProperty(name = "autovoice.speech.backend", havingValue = "omni")
public class OmniBackendConfig {

    private OnlineSpeechProvider createOnlineSpeechProvider(OkHttpClient client, AsrProvider asr,
                                                            LlmProvider businessLlm,
                                                            AppConfig.AutovoiceProperties props,
                                                            McpSkillRegistry registry,
                                                            ChatSystemPromptStore chatPromptStore,
                                                            NavigationDialog navigationDialog,
                                                            AgentExecutionRuntime agentRuntime,
                                                            TravelGuideProvider travelGuide,
                                                            LocationContextEnricher locationEnricher,
                                                            BusinessDialogue businessDialogue) {
        ToolProvider chatTools = () -> {
            List<FunctionTool> tools = new ArrayList<>();
            tools.add(QwenOmniSpeechProvider.exitChatTool());
            tools.addAll(registry.enabledChatToolSpecs());
            return tools;
        };
        OnlineSpeechProvider qwen = new QwenOmniSpeechProvider(client,
                props.secrets().dashscopeApiKey(), QwenOmniSpeechProvider.DEFAULT_ENDPOINT,
                QwenOmniSpeechProvider.DEFAULT_MODEL, QwenOmniSpeechProvider.DEFAULT_VOICE,
                chatTools,
                new McpToolExecutor((name, args) -> registry.callTool("chat", name, args)),
                () -> {
                    String configured = chatPromptStore.get();
                    return configured == null || configured.isBlank()
                            ? QwenOmniSpeechProvider.DEFAULT_CHAT_SYSTEM_PROMPT : configured;
                }, agentRuntime);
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
                asr, businessLlm, qwen, navigationDialog, realtime, travelGuide, locationEnricher, businessDialogue);
    }

    @Bean(destroyMethod = "close")
    public OnlineSpeechProvider onlineSpeechProvider(OkHttpClient client, AsrProvider asr,
                                                     LlmProvider businessLlm,
                                                     AppConfig.AutovoiceProperties props,
                                                     McpSkillRegistry registry,
                                                     ChatSystemPromptStore chatPromptStore,
                                                     NavigationDialog navigationDialog,
                                                     AgentExecutionRuntime agentRuntime,
                                                     TravelGuideProvider travelGuide,
                                                     LocationContextEnricher locationEnricher,
                                                     BusinessDialogue businessDialogue) {
        return createOnlineSpeechProvider(client, asr, businessLlm, props, registry, chatPromptStore,
                navigationDialog, agentRuntime, travelGuide, locationEnricher, businessDialogue);
    }

    public OnlineSpeechProvider onlineSpeechProvider(OkHttpClient client, AsrProvider asr,
                                                     LlmProvider businessLlm,
                                                     AppConfig.AutovoiceProperties props,
                                                     McpSkillRegistry registry,
                                                     ChatSystemPromptStore chatPromptStore,
                                                     NavigationDialog navigationDialog,
                                                     AgentExecutionRuntime agentRuntime,
                                                     TravelGuideProvider travelGuide,
                                                     LocationContextEnricher locationEnricher) {
        return createOnlineSpeechProvider(client, asr, businessLlm, props, registry, chatPromptStore,
                navigationDialog, agentRuntime, travelGuide, locationEnricher, BusinessDialogue.NONE);
    }
}
