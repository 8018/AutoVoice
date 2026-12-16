package com.autovoice.server.app;

import com.autovoice.server.skillmcp.ChatSystemPromptStore;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import com.autovoice.server.skillmcp.SkillConfig;
import com.autovoice.server.skillmcp.SkillPlatformClient;
import com.autovoice.server.skillmcp.SystemPromptStore;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AppConfigSearchProviderTest {
    private static final OkHttpClient HTTP = new OkHttpClient();

    @Test void invalidNavigationBudgetFailsBeforeStartingRegistry() {
        assertThrows(IllegalArgumentException.class, () -> new AppConfig(new MockEnvironment()
                .withProperty("autovoice.navigation.policy.recall-limit", "0")));
    }

    @Test void unknownProviderFailsAtBeanCreation() {
        for (String mode : List.of("unknown", "", "deep-seek")) {
            var error = assertThrows(IllegalStateException.class, () -> registry(mode, null));
            assertTrue(error.getMessage().contains("search-provider"));
        }
    }

    @Test void deepseekRequiresConfiguredKeyWithoutExposingIt() {
        for (String key : List.of("", " ")) {
            var error = assertThrows(IllegalStateException.class, () -> registry("deepseek", key));
            assertTrue(error.getMessage().contains("DeepSeek"));
        }
        assertThrows(IllegalStateException.class, () -> registry("deepseek", null));
    }

    @Test void supportedModesCanCreateRegistryWithoutMakingSearchCalls() throws Exception {
        try (var legacy = registry("amap", null); var deepseek = registry("deepseek", "public-test-key")) {
            assertNotNull(legacy);
            assertNotNull(deepseek);
        }
    }

    @Test void springConfigurationDefaultsToAmapAndAcceptsExplicitDevEnvironment() throws Exception {
        var method = AppConfig.class.getMethod("mcpSkillRegistry", SkillPlatformClient.class,
                SystemPromptStore.class, ChatSystemPromptStore.class, AppConfig.AutovoiceProperties.class,
                OkHttpClient.class, String.class);
        String placeholder = method.getParameters()[5].getAnnotation(Value.class).value();
        assertEquals("amap", new MockEnvironment().resolveRequiredPlaceholders(placeholder));
        assertEquals("deepseek", new MockEnvironment().withProperty("AUTOVOICE_NAVIGATION_SEARCH_PROVIDER", "deepseek")
                .resolveRequiredPlaceholders(placeholder));
        assertEquals("amap", new MockEnvironment().withProperty("AUTOVOICE_NAVIGATION_SEARCH_PROVIDER", "deepseek")
                .withProperty("autovoice.navigation.search-provider", "amap").resolveRequiredPlaceholders(placeholder));
    }

    private static McpSkillRegistry registry(String mode, String key) {
        var secrets = key == null ? null : new AppConfig.AutovoiceProperties.Secrets("", "", "", key, "", "", "", "", "");
        var props = new AppConfig.AutovoiceProperties(null, null, secrets, null, null, null, null);
        var platform = new SkillPlatformClient(HTTP, "", "") {
            @Override public List<SkillConfig> fetchEnabled() { return List.of(); }
            @Override public String fetchSystemPrompt() { return null; }
            @Override public String fetchChatSystemPrompt() { return null; }
        };
        return new AppConfig().mcpSkillRegistry(platform, new SystemPromptStore(), new ChatSystemPromptStore(),
                props, HTTP, mode);
    }
}
