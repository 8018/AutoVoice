package com.autovoice.server.app;

import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.contracts.asr.AsrProvider;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.businesscatalog.context.LocationContextEnricher;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.businesscatalog.speech.RealtimeChatProvider;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.businesscatalog.TravelGuideProvider;
import com.autovoice.server.skillmcp.ChatSystemPromptStore;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import com.autovoice.server.skillmcp.SkillPlatformClient;
import com.autovoice.server.skillmcp.SystemPromptStore;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProvider;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 验证单一 app.jar 下通过 autovoice.speech.backend 运行时互斥装配 Classic / Omni 语音后端。
 */
class SpeechBackendSelectionTest {

    private final ApplicationContextRunner baseRunner = runner("dashscope-key");

    private ApplicationContextRunner runner(String key) {
        return new ApplicationContextRunner()
            // Each case selects its backend independently of the CI matrix environment.
            .withInitializer(ctx -> ctx.getEnvironment().getPropertySources()
                    .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME))
            .withUserConfiguration(ClassicBackendConfig.class, OmniBackendConfig.class)
            .withBean(OkHttpClient.class, OkHttpClient::new)
            .withBean(AsrProvider.class, () -> (pcm, ctx) -> "进入闲聊")
            .withBean(LlmProvider.class, () -> (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText("ok")))
            .withBean(TravelGuideProvider.class, () -> TravelGuideProvider.NONE)
            .withBean(LocationContextEnricher.class, () -> LocationContextEnricher.NONE)
            .withBean(BusinessDialogue.class, () -> BusinessDialogue.NONE)
            .withBean(McpSkillRegistry.class, () -> new McpSkillRegistry(
                    new SkillPlatformClient("", ""), null, new SystemPromptStore(),
                    600_000L, 1_000L, (cfg, timeout) -> null))
            .withBean(ChatSystemPromptStore.class, ChatSystemPromptStore::new)
            .withBean(AgentExecutionRuntime.class, AgentExecutionRuntime::new)
            .withBean(AppConfig.AutovoiceProperties.class, () -> new AppConfig.AutovoiceProperties(
                    null,
                    new AppConfig.AutovoiceProperties.Providers("deepseek", "aliyun", "aliyun"),
                    new AppConfig.AutovoiceProperties.Secrets(
                            "", "", "", "deepseek-key", "", "", "", key, "ws-1"),
                    null, null, null, null));
    }

    @Test
    void defaultsToClassicBackendWhenPropertyMissing() {
        baseRunner
                .run(ctx -> {
                    assertTrue(ctx.containsBean("classicBackendConfig"));
                    assertEquals(1, ctx.getBeansOfType(OnlineSpeechProvider.class).size());
                    assertInstanceOf(ClassicOnlineSpeechProvider.class, ctx.getBean(OnlineSpeechProvider.class));
                });
    }

    @Test
    void selectsClassicBackendWhenExplicitlyConfigured() {
        baseRunner.withPropertyValues("autovoice.speech.backend=classic").run(ctx -> {
            assertTrue(ctx.containsBean("classicBackendConfig"));
            assertEquals(1, ctx.getBeansOfType(OnlineSpeechProvider.class).size());
            assertInstanceOf(ClassicOnlineSpeechProvider.class, ctx.getBean(OnlineSpeechProvider.class));
        });
    }

    @Test
    void selectsOmniBackendWhenConfiguredAtRuntime() {
        var provider = new java.util.concurrent.atomic.AtomicReference<HybridBusinessChatSpeechProvider>();
        var session = new SessionContext("s", "zh", java.util.Map.of());
        baseRunner.withPropertyValues("autovoice.speech.backend=omni").run(ctx -> {
            assertTrue(ctx.containsBean("omniBackendConfig"));
            assertFalse(ctx.containsBean("classicRealtimeChat"));
            assertEquals(1, ctx.getBeansOfType(OnlineSpeechProvider.class).size());
            var hybrid = assertInstanceOf(HybridBusinessChatSpeechProvider.class, ctx.getBean(OnlineSpeechProvider.class));
            provider.set(hybrid);
            assertEquals("ok", hybrid.processText("查天气", session, "before-close").join().reply().text());
        });
        assertTrue(provider.get().processText("查天气", session, "after-close").isCompletedExceptionally());
    }

    private static final String ENABLED = "autovoice.chat.realtime.enabled=true";

    @Test
    void independentRealtimeKeepsClassicAsOnlySpeechProvider() {
        baseRunner.withPropertyValues(ENABLED).run(ctx -> {
            assertEquals(1, ctx.getBeansOfType(RealtimeChatProvider.class).size());
            var online = assertInstanceOf(ClassicOnlineSpeechProvider.class, ctx.getBean(OnlineSpeechProvider.class));
            var result = online.process(new byte[]{1}, new SessionContext("s","zh",java.util.Map.of()),"u").join();
            assertEquals("enter_chat", result.reply().intent().intent());
        });
    }

    @Test
    void disabledNeedsNoKeyAndStillRecognizesEntry() {
        runner("").run(ctx -> {
            assertTrue(ctx.getBeansOfType(RealtimeChatProvider.class).isEmpty());
            var online = ctx.getBean(OnlineSpeechProvider.class);
            var result = online.process(new byte[]{1}, new SessionContext("s","zh",java.util.Map.of()),"u").join();
            assertTrue(result.reply().text().contains("未启用"));
        });
    }

    @Test
    void startupRejectsInvalidRealtimeCombinations() {
        runner(" ").withPropertyValues(ENABLED).run(ctx ->
                assertTrue(ctx.getStartupFailure().getMessage().contains("DashScope")));
        baseRunner.withPropertyValues(ENABLED, "autovoice.chat.realtime.model=invalid").run(ctx ->
                assertTrue(ctx.getStartupFailure().getMessage().contains("autovoice.chat.realtime.model")));
        baseRunner.withPropertyValues(ENABLED, "autovoice.speech.backend=omni").run(ctx ->
                assertTrue(org.springframework.core.NestedExceptionUtils.getMostSpecificCause(ctx.getStartupFailure())
                        .getMessage().contains("conflicts")));
    }
}
