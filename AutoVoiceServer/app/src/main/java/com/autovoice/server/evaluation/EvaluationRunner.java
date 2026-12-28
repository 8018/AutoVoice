package com.autovoice.server.evaluation;
import com.autovoice.server.contracts.dialogue.Reply;

import com.autovoice.server.app.GatewayModelTransport;

import com.fasterxml.jackson.databind.JsonNode;
import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.server.businesscatalog.context.RequestLocation;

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
    private final BusinessToolAssembly.ReadSettings reads;

    EvaluationRunner(String build, String token, String manager, String endpoint, String key, OkHttpClient client) {
        this(build, token, manager, endpoint, key, client, BusinessToolAssembly.ReadSettings.OFF);
    }

    EvaluationRunner(String build, String token, String manager, String endpoint, String key, OkHttpClient client,
                     BusinessToolAssembly.ReadSettings reads) {
        this.reads = reads;
        this.build = build;
        this.token = token;
        this.manager = manager.replaceAll("/+$","");
        this.endpoint = endpoint;
        this.key = key;
        this.client = client.newBuilder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).callTimeout(Duration.ofSeconds(10)).build();
    }

    Result<JsonNode> run(Run<JsonNode> run) {
        var gate = new EvaluationGate(System::nanoTime);
        var trace = new EvaluationTrace(run);
        Reply reply = null;
        try {
            if (!valid(run)) {
                trace.fail("unverified_manifest_or_input");
                return trace.finish(null);
            }
            var clock = Clock.fixed(Instant.parse(run.clock()),ZoneOffset.UTC);
            var policy = JSON.convertValue(run.manifest().policy(),NavigationSearchPolicy.class);
            try (var sources = new EvaluationSources(run,trace,client,manager,token,gate);
                 var registry = registry(run,sources,clock,policy)) {
                registry.refresh();
                if (!matches(registry,run.manifest())) {
                    trace.fail("catalog_mismatch");
                    return trace.finish(null);
                }
                var ctx = context(run,clock);
                var navigation = registry.currentSnapshot().capability(NavigationCapability.Bound.class);
                if (navigation.isPresent()) {
                    ctx = navigation.get().enrichLocation(ctx,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(2500), gate);
                }
                boolean replay = "replay".equals(run.mode());
                var http = client.newBuilder();
                // Even a preconfigured client cannot bypass the offline interceptor.
                http.interceptors().addFirst(trace::model);
                try (var runtime = new AgentExecutionRuntime();
                     var model = new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, new GatewayModelTransport(http.build()),replay?"isolated":key,
                        replay?"https://model.invalid/":endpoint,(id,event)->{},
                        trace.trace(BusinessToolAssembly.businessTools(registry, reads.policy(clock, replay))),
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
                    var future = requested
                            ? turns.complete(ctx,run.input(),"current",gate.bind(model),gate)
                            : model.chat(run.input(),ctx,null,gate);
                    try {
                        reply = future.get(gate.left(),TimeUnit.NANOSECONDS);
                        if (requested) {
                            trace.downlink(GatewayCodec.finalFrame(ctx,reply,"evaluation","current",
                                    Boolean.TRUE.equals(payload.get("streamed"))));
                        }
                    } finally {
                        gate.close();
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
            trace.fail(gate.expired() ? "timeout" : "cancelled");
        } catch (TimeoutException timeout) {
            trace.fail("timeout");
        } catch (ExecutionException execution) {
            Throwable cause = execution;
            while (cause.getCause()!=null && cause.getCause()!=cause) cause = cause.getCause();
            trace.fail(gate.expired() || cause instanceof TimeoutException || cause instanceof InterruptedIOException ? "timeout" :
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
        if (!"ok".equals(state.status()) || !state.capabilities()
                .equals(manifest.capabilities()) || state.sources().size()!=manifest.sources().size()) return false;
        if ((!manifest.skills().isEmpty() || !manifest.routes().isEmpty()) && state.platform().managed()) {
            var platform = state.platform();
            if (!state.chatSources().equals(manifest.chatSources()) || !platform.skills().equals(manifest.skills()) || !platform.routes().equals(manifest.routes())
                    || !platform.grants().equals(manifest.grants())
                    || platform.releaseSeq() != manifest.releaseSeq()
                    || !platform.releaseId().equals(manifest.releaseId())) return false;
        }
        var bySource = new java.util.HashMap<String, RuntimeManifest.Source>();
        for (var source : state.sources()) bySource.put(source.id(), source);
        for (var expected : manifest.sources()) {
            var observed = bySource.get(expected.id());
            if (observed == null || !expected.features().equals(observed.features())) return false;
        }
        return state.bindings().stream().allMatch(binding -> "active".equals(binding.status()))
                && state.bindings().equals(manifest.bindings());
    }

    private McpSkillRegistry registry(Run<JsonNode> run, EvaluationSources sources, Clock clock, NavigationSearchPolicy policy) {
        var m = run.manifest();
        var catalog = new LinkedHashMap<String,RuntimeManifest.Source>();
        for (var group : List.of(m.sources(), m.chatSources())) {
            for (var source : group)
                if (catalog.put(source.id(),source)!=null) throw new IllegalArgumentException("duplicate source");
        }
        var platform = new SkillPlatformClient("","") {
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
                var tools = new HashMap<String,Long>();
                var revisions = new HashMap<String,Long>();
                if ("observe".equals(reads.verification()) || "enforce".equals(reads.verification())) {
                    catalog.forEach((id, source) -> revisions.put(id, source.revision()));
                    for (var skill : m.skills()) for (var binding : skill.bindings()) {
                        // An ambiguous revision must never select a parser or break the legacy path.
                        tools.merge(binding.key(), binding.toolRevision(), (a, b) -> a.equals(b) ? a : -1L);
                    }
                    tools.values().removeIf(revision -> revision < 0);
                }
                return new PlatformConfig(m.releaseId(), m.releaseSeq(), m.contentHash(), "",
                        List.of(m.contentHash()), run.prompt(), "", m.sources(), m.chatSources(),
                        m.skills(), m.routes(), m.grants(), List.of(), tools, revisions);
            }
        };
        var navigation = IsolatedNavigation.create(m.searchProvider(),policy,clock,sources::search,sources::map);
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
