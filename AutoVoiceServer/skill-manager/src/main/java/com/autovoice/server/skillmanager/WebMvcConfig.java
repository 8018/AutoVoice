package com.autovoice.server.skillmanager;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 注册平台鉴权拦截器（/api/skills/** 与 /api/admin/**；login/logout 放行）。 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final SkillProperties props;

    public WebMvcConfig(SkillProperties props) {
        this.props = props;
        // 空 token = 管理界面"静默开门"：启动期快速失败（不放 SkillProperties compact ctor——
        // 那里只归一化，测试用默认值直接构造 record 不应触发启动语义）
        if (props.adminToken() == null || props.adminToken().isBlank()) {
            throw new IllegalStateException(
                    "autovoice.skill-manager.admin-token 不能为空（SKILL_MANAGER_ADMIN_TOKEN）");
        }
        // service-token 仅在启用 webhook 推送（gatewayWebhookUrl 非空）时要求：feature 启用才校验
        if ((props.gatewayWebhookUrl() != null && !props.gatewayWebhookUrl().isBlank())
                && (props.serviceToken() == null || props.serviceToken().isBlank())) {
            throw new IllegalStateException(
                    "autovoice.skill-manager.service-token 不能为空（SKILL_SERVICE_TOKEN）：已配置 gateway-webhook-url");
        }
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new AdminAuthInterceptor(adminSessionStore(), props.serviceToken()))
                .addPathPatterns("/api/skills/**", "/api/admin/**", "/api/config/**")
                .excludePathPatterns("/api/admin/studio/**", "/api/admin/capabilities", "/api/admin/runtime")
                .excludePathPatterns("/api/admin/platform", "/api/admin/platform/**")
                .excludePathPatterns("/api/admin/login", "/api/admin/logout");
        // Gateway credentials do not authorize draft, platform writes or runtime inspection.
        registry.addInterceptor(new AdminAuthInterceptor(adminSessionStore(), ""))
                .addPathPatterns("/api/admin/studio", "/api/admin/studio/**", "/api/admin/capabilities",
                        "/api/admin/runtime", "/api/admin/platform", "/api/admin/platform/**");
    }

    /** D03b 管理会话存储:TTL 由配置注入,时钟可替换(测试用)。 */
    @Bean
    public AdminSessionStore adminSessionStore() {
        return new AdminSessionStore(System::currentTimeMillis, props.adminSessionTtlMs());
    }

    /** D03b 登录限流器:固定窗口,按来源 IP 计数。 */
    @Bean
    public LoginRateLimiter loginRateLimiter() {
        return new LoginRateLimiter(System::currentTimeMillis);
    }

    @Bean
    public ConfigService configService(SqliteSkillStore store, SkillWebhookNotifier notifier) {
        return new ConfigService(store, notifier);
    }

    /**
     * 平台级配置（system prompt）。显式 @Bean 定义覆盖组件扫描装配（ConfigController
     * 同时是 @RestController）：adminToken 由此方法注入，删掉本 @Bean 会让扫描装配
     * 因构造参数缺失失败。
     */
    @Bean
    public ConfigController configController(ConfigService service, SkillProperties props,
                                             AdminSessionStore sessions) {
        return new ConfigController(service, props, sessions);
    }

    @Bean
    public SkillService skillService(SqliteSkillStore store, SkillWebhookNotifier notifier, RuntimeManifestClient runtime) {
        return new SkillService(store, notifier, System::currentTimeMillis, runtime);
    }

    @Bean
    public SqliteSkillStore sqliteSkillStore(SkillProperties props) {
        SqliteSkillStore store = new SqliteSkillStore(props.dbPath(), () ->
                RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs
                        && switch (attrs.getRequest().getMethod()) {
                            case "GET", "HEAD", "OPTIONS" -> true;
                            default -> false;
                        });
        store.init();
        return store;
    }

    @Bean
    public SkillWebhookNotifier skillWebhookNotifier(SkillProperties props) {
        return new SkillWebhookPublisher(new okhttp3.OkHttpClient(),
                props.gatewayWebhookUrl(), props.serviceToken());
    }

    @Bean
    public McpDiscoveryClient mcpDiscoveryClient(SkillProperties props) {
        return new McpDiscoveryClient(props.mcpConnectTimeoutMs());
    }

    @Bean
    public SkillPlatformStore skillPlatformStore(SqliteSkillStore store) {
        return new SkillPlatformStore(store);
    }

    @Bean
    public SkillPlatformService skillPlatformService(SqliteSkillStore store, SkillPlatformStore platform,
            ConfigService config, RuntimeManifestClient runtime, StudioEvaluationClient evaluations,
            SkillWebhookNotifier notifier) {
        return new SkillPlatformService(store, platform, config, runtime, evaluations, notifier);
    }

    @Bean
    public SkillPlatformController skillPlatformController(SkillPlatformService service, McpDiscoveryClient discovery) {
        return new SkillPlatformController(service, discovery);
    }

    @Bean
    public SkillPlatformRuntimeController skillPlatformRuntimeController(SkillPlatformService service) {
        return new SkillPlatformRuntimeController(service);
    }

    @Bean
    public org.springframework.boot.ApplicationRunner skillPlatformTaskRecovery(SkillPlatformService service) {
        return args -> service.recoverTasks();
    }
}
