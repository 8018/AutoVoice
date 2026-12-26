package com.autovoice.server.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.server.businesscatalog.context.RequestLocation;
import com.autovoice.server.businesscatalog.tools.ToolCapability;

import com.autovoice.server.navigationmodel.NavigationModelPolicy;
import com.autovoice.server.app.BusinessToolAssembly;
import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.app.NavigationTurnService;
import com.autovoice.server.gateway.GatewayCodec;
import com.autovoice.protocol.navigation.NavigationWire;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.skill.*;
import com.autovoice.server.contracts.skill.EvaluationContract.*;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.navigationcap.IsolatedNavigation;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.autovoice.server.skillmcp.*;
import com.fasterxml.jackson.core.type.TypeReference;
import okhttp3.OkHttpClient;

import java.io.InterruptedIOException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static com.autovoice.server.evaluation.EvaluationTrace.JSON;

/** Reconstruct a single frozen publication. No background pull, device, webhook or persistent telemetry. */
final class EvaluationRunner {
    private final String build, token, manager, endpoint, key;
    private final OkHttpClient client;

    EvaluationRunner(String build, String token, String manager, String endpoint, String key, OkHttpClient client) {
        this.build = build;
        this.token = token;
        this.manager = manager.replaceAll("/+$","");
        this.endpoint = endpoint;
        this.key = key;
        this.client = client.newBuilder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).callTimeout(Duration.ofSeconds(10)).build();
    }

    Result<JsonNode> run(Run<JsonNode> run) {
        var trace = new EvaluationTrace(run);
        Reply reply = null;
        try {
            if (!valid(run)) {
                trace.fail("unverified_manifest_or_input");
                return trace.finish(null);
            }
            var clock = Clock.fixed(Instant.parse(run.clock()),ZoneOffset.UTC);
            var policy = JSON.convertValue(run.manifest().policy(),NavigationSearchPolicy.class);
            try (var sources = new EvaluationSources(run,trace,client,manager,token);
                 var registry = registry(run,sources,clock,policy)) {
                registry.refresh();
                if (!matches(registry,run.manifest())) {
                    trace.fail("catalog_mismatch");
                    return trace.finish(null);
                }
                var ctx = context(run,clock);
                var navigation = registry.currentSnapshot().capability(NavigationCapability.Bound.class);
                if (navigation.isPresent()) {
                    ctx = navigation.get().enrichLocation(ctx,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(2500), StageGate.OPEN);
                }
                boolean replay = "replay".equals(run.mode());
                var http = client.newBuilder();
                // Even a preconfigured client cannot bypass the offline interceptor.
                http.interceptors().addFirst(trace::model);
                try (var runtime = new AgentExecutionRuntime();
                     var model = new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, http.build(),replay?"isolated":key,
                        replay?"https://model.invalid/":endpoint,(id,event)->{},
                        trace.trace(BusinessToolAssembly.businessTools(registry)),
                        DeepSeekLlmProvider.DEFAULT_TOOL_LOOP_BUDGET_MS,null,null,runtime)) {
                    var payload = JSON.convertValue(run.context(),new TypeReference<Map<String,Object>>(){});
                    boolean requested = payload.get("capabilities") instanceof List<?> caps && caps.contains(NavigationWire.CAPABILITY);
                    if (requested != payload.containsKey("navigationContext"))
                        throw new IllegalArgumentException("inconsistent navigation negotiation");
                    var turns = new NavigationTurnService(requested,registry,runtime,clock);
                    if (requested) {
                        if (!turns.available()) throw new IllegalArgumentException("navigation unavailable");
                        ctx = ctx.withAttr(NavigationTurns.CONNECTION,new NavigationTurns.Connection(run.runId(),"evaluation",turns))
                                .withAttr(NavigationTurns.INPUT,GatewayCodec.navigationInput("text_request",payload));
                    }
                    var future = requested ? turns.complete(ctx,run.input(),"current",model) : model.chat(run.input(),ctx);
                    try {
                        reply = future.get(25,TimeUnit.SECONDS);
                        if (requested) {
                            trace.downlink(GatewayCodec.finalFrame(ctx,reply,"evaluation","current",
                                    Boolean.TRUE.equals(payload.get("streamed"))));
                        }
                    } finally {
                        if (!future.isDone()) future.cancel(true);
                    }
                } finally {
                    sources.close();
                    trace.checkRelease(registry.currentSnapshot());
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            trace.fail("cancelled");
        } catch (CancellationException cancelled) {
            trace.fail("cancelled");
        } catch (TimeoutException timeout) {
            trace.fail("timeout");
        } catch (ExecutionException execution) {
            Throwable cause = execution;
            while (cause.getCause()!=null && cause.getCause()!=cause) cause = cause.getCause();
            trace.fail(cause instanceof TimeoutException || cause instanceof InterruptedIOException ? "timeout" :
                    cause instanceof CancellationException || cause instanceof InterruptedException ? "cancelled" : "model_error");
        } catch (RuntimeException | java.io.IOException invalid) {
            trace.fail("invalid_run");
        }
        return trace.finish(reply);
    }

    private boolean valid(Run<JsonNode> run) {
        var m = run.manifest();
        return m != null && !build.isBlank() && build.equals(m.buildSha()) && m.snapshotVersion()>0
                && "ok".equals(m.lastRefreshStatus()) && DeepSeekLlmProvider.MODEL.equals(m.model())
                && m.validHashes(run.prompt()) && run.context().isObject() && run.history().isArray()
                && run.fixtures().isArray() && !run.input().isBlank() && !run.runId().isBlank()
                && !run.caseId().isBlank() && Set.of("baseline","candidate").contains(run.variant())
                && switch (run.mode()) {
                    case "replay" -> run.modelTurns().isArray();
                    case "model","readonly" -> !key.isBlank() && !endpoint.isBlank();
                    default -> false;
                }
                && m.sources().stream().allMatch(s -> s.connected() && "llm".equals(s.scope())
                    && !Set.of("deepseek-search","amap-rest").contains(s.id()));
    }

    private static boolean matches(McpSkillRegistry registry,RuntimeManifest manifest) {
        var state = registry.runtimeState();
        if (!"ok".equals(state.status()) || !state.capabilities().stream().map(ToolCapability::descriptor).toList()
                .equals(manifest.capabilities()) || state.sources().size()!=manifest.sources().size()) return false;
        if ((!manifest.skills().isEmpty() || !manifest.routes().isEmpty()) && registry.platformConfig().managed()) {
            var platform = registry.platformConfig();
            if (!platform.skills().equals(manifest.skills()) || !platform.routes().equals(manifest.routes())
                    || !platform.grants().equals(manifest.grants())
                    || platform.releaseSeq() != manifest.releaseSeq()
                    || !platform.releaseId().equals(manifest.releaseId())) return false;
        }
        var bindings = new ArrayList<RuntimeManifest.Binding>();
        for (var source : manifest.sources()) {
            var features = new java.util.TreeSet<String>();
            for (var capability : state.capabilities()) {
                if (!capability.accepts(source.id(),source.scope(),source.declarations())) continue;
                var bound = state.bound().get(capability.name());
                if (bound == null || bound.tool().isEmpty()) return false;
                features.addAll(bound.features());
                bindings.add(new RuntimeManifest.Binding(source.id(),source.scope(),capability.name(),capability.toolName(),
                        "active",List.of(),List.copyOf(bound.internalTools())));
            }
            if (!source.features().equals(List.copyOf(features))) return false;
        }
        return bindings.equals(manifest.bindings());
    }

    private McpSkillRegistry registry(Run<JsonNode> run, EvaluationSources sources, Clock clock, NavigationSearchPolicy policy) {
        var m = run.manifest();
        var catalog = new LinkedHashMap<String,RuntimeManifest.Source>();
        for (var source : m.sources()) {
            if (catalog.put(source.id(),source)!=null) throw new IllegalArgumentException("duplicate source");
        }
        var platform = new SkillPlatformClient(client,"","") {
            public List<SkillConfig> fetchEnabled() {
                return catalog.values().stream()
                        .filter(s -> !DeviceActionCatalog.KIND.equals(s.effectiveKind()))
                        .map(s->new SkillConfig(s.id(),s.id(),"",s.scope(),
                        s.features().contains(NavigationCapability.ROUTE_PREVIEW)?"amap-rest":"","","","",true,s.revision(),s.declarations())).toList();
            }
            public String fetchSystemPrompt() { return run.prompt(); }
            public String fetchChatSystemPrompt() { return ""; }
            public PlatformConfig fetchPlatformConfig() {
                if (!m.managedForRuntime()) return null;
                return new PlatformConfig(m.releaseId(), m.releaseSeq(), m.contentHash(), "",
                        List.of(m.contentHash()), run.prompt(), "", m.sources(), m.chatSources(),
                        m.skills(), m.routes(), m.grants(), List.of(), Map.of(), Map.of());
            }
        };
        var search = new OkHttpClient.Builder().addInterceptor(sources::search).build();
        var navigation = IsolatedNavigation.create(m.searchProvider(),policy,clock,search,sources::map);
        return new McpSkillRegistry(platform,BusinessToolAssembly.dynamicInjector(),
                new SystemPromptStore(),new ChatSystemPromptStore(),60000,5000,
                (config,timeout)->sources.session(config,catalog.get(config.id())),
                BusinessToolAssembly.capabilities(navigation));
    }

    private static SessionContext context(Run<JsonNode> run, Clock clock) {
        var payload = JSON.convertValue(run.context(),new TypeReference<Map<String,Object>>(){});
        var history = JSON.convertValue(run.history(),new TypeReference<List<RequestMemory.Turn>>(){});
        var memory = new RequestMemory("evaluation","current",history.size(),history);
        var context = new SessionContext(run.runId(),run.context().path("language").asText("zh-CN"),
                Map.of("requestClock",clock, "requestId",memory.requestId(),"conversationId",memory.conversationId(),
                        RequestMemory.FIELD,memory,Reply.MARKDOWN,Boolean.TRUE.equals(payload.get(Reply.MARKDOWN))));
        return RequestLocation.replace(context,payload,clock.millis());
    }
}
