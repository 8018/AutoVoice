package com.autovoice.server.app;

import com.autovoice.server.contracts.AsrProvider;
import com.autovoice.server.contracts.BusinessDialogue;
import com.autovoice.server.contracts.LlmProvider;
import com.autovoice.server.businesscatalog.context.LocationContextEnricher;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.TravelGuideProvider;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.RealtimeChatProvider;
import com.autovoice.server.skillmcp.ChatSystemPromptStore;
import com.autovoice.server.speechclassic.ChatEntryPolicy;
import com.autovoice.server.speechqwenomni.QwenOmniRealtimeChatProvider;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Classic 后端配置：默认启用（autovoice.speech.backend=classic 或未配置时）。 */
@Configuration
@ConditionalOnProperty(name = "autovoice.speech.backend", havingValue = "classic", matchIfMissing = true)
public class ClassicBackendConfig {

    public OnlineSpeechProvider onlineSpeechProvider(AsrProvider asr, LlmProvider llm,
                                                     TravelGuideProvider travelGuide,
                                                     LocationContextEnricher locationEnricher) {
        return onlineSpeechProvider(asr, llm, travelGuide, locationEnricher, BusinessDialogue.NONE);
    }

    public OnlineSpeechProvider onlineSpeechProvider(AsrProvider asr, LlmProvider llm,
                                                     TravelGuideProvider travelGuide,
                                                     LocationContextEnricher locationEnricher,
                                                     BusinessDialogue businessDialogue) {
        return onlineSpeechProvider(asr, llm, travelGuide, locationEnricher, businessDialogue, false);
    }

    @Bean("onlineSpeechProvider")
    public OnlineSpeechProvider classicSpeech(AsrProvider asr, LlmProvider llm,
            TravelGuideProvider travelGuide, LocationContextEnricher locationEnricher,
            BusinessDialogue businessDialogue,
            @org.springframework.beans.factory.annotation.Qualifier("classicRealtimeChat")
            java.util.Optional<RealtimeChatProvider> realtime) {
        return onlineSpeechProvider(asr, llm, travelGuide, locationEnricher, businessDialogue, realtime.isPresent());
    }

    public OnlineSpeechProvider onlineSpeechProvider(AsrProvider asr, LlmProvider llm,
            TravelGuideProvider travelGuide, LocationContextEnricher locationEnricher,
            BusinessDialogue businessDialogue, boolean enabled) {
        return new ClassicOnlineSpeechProvider(asr, llm, travelGuide, locationEnricher, businessDialogue,
                enabled ? ChatEntryPolicy.ENABLED : ChatEntryPolicy.DISABLED);
    }

    @Bean
    @ConditionalOnProperty(name = "autovoice.chat.realtime.enabled", havingValue = "true")
    public RealtimeChatProvider classicRealtimeChat(OkHttpClient client, AppConfig.AutovoiceProperties props,
            ChatSystemPromptStore prompts,
            @Value("${autovoice.chat.realtime.model:" + QwenOmniRealtimeChatProvider.DEFAULT_MODEL + "}") String model) {
        var secrets = props.secrets();
        if (secrets == null || secrets.dashscopeApiKey() == null || secrets.dashscopeApiKey().isBlank()) {
            throw new IllegalStateException("Classic realtime chat requires a DashScope API key");
        }
        if (!model.matches("[a-zA-Z0-9._-]+-realtime(?:-[a-zA-Z0-9._-]+)?")) {
            throw new IllegalStateException("Invalid autovoice.chat.realtime.model");
        }
        var qwenRealtime = new QwenOmniRealtimeChatProvider(client, secrets.dashscopeApiKey(),
                secrets.dashscopeWorkspaceId(), model, QwenOmniRealtimeChatProvider.DEFAULT_VOICE, () -> {
                    String prompt = prompts.get();
                    return prompt == null || prompt.isBlank()
                            ? QwenOmniRealtimeChatProvider.DEFAULT_SYSTEM_PROMPT : prompt;
                });
        return qwenRealtime::open;
    }
}
