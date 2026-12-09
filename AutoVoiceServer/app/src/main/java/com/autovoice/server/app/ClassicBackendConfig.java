package com.autovoice.server.app;

import com.autovoice.server.contracts.AsrProvider;
import com.autovoice.server.contracts.BusinessDialogue;
import com.autovoice.server.contracts.LlmProvider;
import com.autovoice.server.contracts.LocationContextEnricher;
import com.autovoice.server.contracts.NavigationDialog;
import com.autovoice.server.contracts.OnlineSpeechProvider;
import com.autovoice.server.contracts.TravelGuideProvider;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Classic 后端配置：默认启用（autovoice.speech.backend=classic 或未配置时）。 */
@Configuration
@ConditionalOnProperty(name = "autovoice.speech.backend", havingValue = "classic", matchIfMissing = true)
public class ClassicBackendConfig {

    public OnlineSpeechProvider onlineSpeechProvider(AsrProvider asr, LlmProvider llm,
                                                     NavigationDialog navigationDialog,
                                                     TravelGuideProvider travelGuide,
                                                     LocationContextEnricher locationEnricher) {
        return new ClassicOnlineSpeechProvider(asr, llm, navigationDialog, travelGuide, locationEnricher);
    }

    @Bean
    public OnlineSpeechProvider onlineSpeechProvider(AsrProvider asr, LlmProvider llm,
                                                     NavigationDialog navigationDialog,
                                                     TravelGuideProvider travelGuide,
                                                     LocationContextEnricher locationEnricher,
                                                     BusinessDialogue businessDialogue) {
        return new ClassicOnlineSpeechProvider(
                asr, llm, navigationDialog, travelGuide, locationEnricher, businessDialogue);
    }
}
