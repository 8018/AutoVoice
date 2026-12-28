package com.autovoice.server.evaluation;

import com.autovoice.server.app.EvaluationConfiguration;
import com.autovoice.server.app.SkillRuntimeController;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import okhttp3.OkHttpClient;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

/** Explicit graph only. Do not scan the gateway, WebSockets, telemetry or refresh components. */
@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
@Import(EvaluationController.class)
public class EvaluationApplication implements EvaluationConfiguration {
    @Bean
    EvaluationRunner evaluationRunner(Environment environment) {
        var token = environment.getRequiredProperty("AUTOVOICE_EVALUATION_TOKEN");
        if (token.isBlank()) throw new IllegalArgumentException("AUTOVOICE_EVALUATION_TOKEN required");
        return new EvaluationRunner(SkillRuntimeController.installedBuild(), token,
                environment.getProperty("AUTOVOICE_EVALUATION_MANAGER_URL", ""),
                environment.getProperty("AUTOVOICE_EVALUATION_MODEL_URL", DeepSeekLlmProvider.DEFAULT_ENDPOINT),
                environment.getProperty("AUTOVOICE_EVALUATION_MODEL_KEY", ""), new OkHttpClient(),
                com.autovoice.server.app.BusinessToolAssembly.ReadSettings.from(environment));
    }
}
