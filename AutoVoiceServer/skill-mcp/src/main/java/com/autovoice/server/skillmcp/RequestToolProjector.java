package com.autovoice.server.skillmcp;
import com.autovoice.server.contracts.skill.DeviceActionCatalog;
import com.autovoice.server.agentloop.ToolSchemaCompactor;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.RequestMemory;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.skill.SkillRouter;
import com.autovoice.server.contracts.tools.FunctionTool.ToolCapability;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolProvider;
import com.autovoice.server.contracts.tools.ToolExecutor;
import com.autovoice.server.contracts.tools.ToolCallTrace;
import com.autovoice.server.contracts.TurnContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Projects one leased publication into request-specific prompts, tools and grants. */
final class RequestToolProjector {
    interface Dispatch {
        String execute(RegistrySnapshot current, String scope, String name, String args, ToolCallTrace trace,
                       ToolCapability.Invocation invocation, Set<String> allowed, String range, String skillId);
    }

    record Publication(RegistrySnapshot snapshot, RegistrySnapshot.Lease lease) {}

    private final ToolInjector injector;
    private final java.util.function.Supplier<RegistrySnapshot> currentSnapshot;
    private final java.util.function.Supplier<Publication> acquire;
    private final Dispatch dispatch;
    interface Authorization {
        boolean allows(RegistrySnapshot pinned, ReadAccess access, ReadPolicy policy);
    }
    private final Authorization authorization;

    RequestToolProjector(ToolInjector injector, java.util.function.Supplier<RegistrySnapshot> currentSnapshot,
                         java.util.function.Supplier<Publication> acquire, Dispatch dispatch, Authorization authorization) {
        this.injector = injector;
        this.currentSnapshot = currentSnapshot;
        this.acquire = acquire;
        this.dispatch = dispatch;
        this.authorization = authorization;
    }

    List<FunctionTool> specs(RegistrySnapshot current, String scope, Set<String> allowed) {
        List<FunctionTool> raw = rawToolSpecs(current, scope, allowed);
        List<FunctionTool> visible = new ArrayList<>(injector.inject(raw));
        if (allowed == null || current.bindings().isEmpty()) {
            current.bindings().forEach((key, binding) -> {
                if (key.startsWith(ownerKey(scope, "")) && binding.alwaysDirect()) {
                    binding.tool().filter(tool -> visible.stream().noneMatch(t -> t.name().equals(tool.name())))
                            .ifPresent(visible::add);
                }
            });
        }
        return ToolSchemaCompactor.compact(visible);
    }

    public ToolProvider requestTools(String scope, List<FunctionTool> builtins, String defaultPrompt) {
        return requestTools(scope, builtins, defaultPrompt, null);
    }

    /**
     * @param explicitSkill when set (single-skill workspace/evaluation), pins the selected skill;
     *                      full-path calls leave it null and use deterministic routing.
     */
    public ToolProvider requestTools(String scope, List<FunctionTool> builtins, String defaultPrompt,
                                     String explicitSkill) {
        return requestTools(scope, builtins, defaultPrompt, explicitSkill, ReadPolicy.OFF);
    }

    ToolProvider requestTools(String scope, List<FunctionTool> builtins, String defaultPrompt,
                              String explicitSkill, ReadPolicy policy) {
        if (!Set.of("llm", "chat").contains(scope)) throw new IllegalArgumentException("unknown scope");
        var fixed = List.copyOf(builtins);
        return new ToolProvider() {
            private List<FunctionTool> combineLegacy(RegistrySnapshot current) {
                List<FunctionTool> result = new ArrayList<>(fixed);
                current.bindings().forEach((key, binding) -> {
                    if (key.startsWith(ownerKey(scope, ""))) {
                        var suppressed = binding.suppressedBuiltins();
                        result.removeIf(tool -> suppressed.contains(tool.name()));
                    }
                });
                result.addAll(specs(current, scope, null));
                return result;
            }
            /** System route keeps only trusted builtins and capability facades, never configurable skill tools. */
            private List<FunctionTool> combineSystem(RegistrySnapshot current) {
                List<FunctionTool> result = new ArrayList<>(fixed);
                current.bindings().forEach((key, binding) -> {
                    if (key.startsWith(ownerKey(scope, ""))) {
                        var suppressed = binding.suppressedBuiltins();
                        result.removeIf(tool -> suppressed.contains(tool.name()));
                        if (binding.alwaysDirect()) {
                            binding.tool().filter(tool -> result.stream().noneMatch(t -> t.name().equals(tool.name())))
                                    .ifPresent(result::add);
                        }
                    }
                });
                return ToolSchemaCompactor.compact(result);
            }
            private Set<String> systemAllowed(RegistrySnapshot current) {
                Set<String> result = new LinkedHashSet<>();
                current.bindings().forEach((key, binding) -> {
                    if (key.startsWith(ownerKey(scope, "")) && binding.alwaysDirect()) {
                        String source = current.bindingSource(key);
                        String tool = key.substring(ownerKey(scope, "").length());
                        if (source != null) result.add(source + "/" + tool);
                    }
                });
                return result;
            }
            @Override public List<FunctionTool> enabledTools() {
                var current = currentSnapshot.get();
                if (!current.managed()) return combineLegacy(current);
                if ("llm".equals(scope)) {
                    var available = availableTools(current, scope);
                    Set<String> keys = new LinkedHashSet<>();
                    for (var grant : current.platform().grants()) if (grant != null)
                        for (var ref : grant.tools()) if (available.containsKey(ref.key())) keys.add(ref.key());
                    return specs(current, scope, keys);
                }
                var available = availableTools(current, scope);
                Set<String> keys = new LinkedHashSet<>(available.keySet());
                List<FunctionTool> chatTools = new ArrayList<>(fixed);
                for (var tool : specs(current, scope, keys))
                    if (chatTools.stream().noneMatch(t -> t.name().equals(tool.name()))) chatTools.add(tool);
                return chatTools;
            }
            @Override public Request open(ToolExecutor ignored, java.util.function.Supplier<String> unused) {
                return open(ignored, unused, null);
            }
            @Override public Request open(ToolExecutor ignored, java.util.function.Supplier<String> unused,
                                          ToolCapability.Invocation invocation) {
                return open(ignored, unused, invocation, null, null);
            }
            @Override public Request open(ToolExecutor ignored, java.util.function.Supplier<String> unused,
                                          ToolCapability.Invocation invocation, String input, SessionContext context) {
                var publication = acquire.get();
                var current = publication.snapshot();
                var lease = publication.lease();
                try {
                    String prompt;
                    List<FunctionTool> visible;
                    Set<String> allowed;
                    SkillRouter.Decision decision;
                    String selectedRange = SkillRouter.RANGE_NONE;
                    String selectedSkill = "";
                    if (!current.managed()) {
                        prompt = "chat".equals(scope) ? current.chatSystemPrompt() : current.systemPrompt();
                        visible = combineLegacy(current);
                        allowed = null;
                        decision = null;
                    } else if ("chat".equals(scope)) {
                        var assembled = assembleChat(current, defaultPrompt);
                        prompt = assembled.prompt().isBlank() ? defaultPrompt : assembled.prompt();
                        List<FunctionTool> combined = new ArrayList<>(fixed);
                        for (var tool : assembled.tools())
                            if (combined.stream().noneMatch(t -> t.name().equals(tool.name()))) combined.add(tool);
                        visible = applyInjector(current, combined);
                        allowed = Set.copyOf(assembled.allowedKeys());
                        decision = assembled.decision();
                        selectedRange = assembled.range();
                        selectedSkill = assembled.skillId();
                    } else {
                        var assembled = assembleBusiness(current, input, context, defaultPrompt, explicitSkill);
                        decision = assembled.decision();
                        selectedRange = assembled.range();
                        selectedSkill = assembled.skillId();
                        if (decision.kind() == SkillRouter.Kind.SYSTEM) {
                            prompt = assembled.prompt().isBlank() ? defaultPrompt : assembled.prompt();
                            visible = combineSystem(current);
                            allowed = systemAllowed(current);
                            if (invocation != null && invocation.requestedSystemTool().isPresent()) {
                                String requested = invocation.requestedSystemTool().orElseThrow();
                                visible = visible.stream().filter(t -> requested.equals(t.name())).toList();
                                allowed = allowed.stream().filter(key -> key.endsWith("/" + requested))
                                        .collect(java.util.stream.Collectors.toUnmodifiableSet());
                            }
                        } else {
                            prompt = assembled.prompt().isBlank() ? defaultPrompt : assembled.prompt();
                            visible = applyInjector(current, assembled.tools());
                            allowed = Set.copyOf(assembled.allowedKeys());
                        }
                    }
                    var read = policy.enabled() && current.managed() && "llm".equals(scope)
                            ? readView(current, input, context, explicitSkill, invocation, decision, policy, visible) : null;
                    if (read != null && !policy.observe()) {
                        visible = read.tools();
                        prompt = current.platform().businessPrompt();
                    }
                    final String fixedPrompt = prompt == null ? (defaultPrompt == null ? "" : defaultPrompt) : prompt;
                    final Set<String> fixedAllowed = allowed;
                    final SkillRouter.Decision fixedDecision = decision;
                    final String fixedRange = selectedRange;
                    final String fixedSkill = selectedSkill;
                    var executor = McpToolExecutor.traced((name, args, trace) -> {
                        try (var worker = lease.retain()) {
                            if (read != null && !policy.observe()) {
                                var access = read.owners().get(name);
                                if (access == null || !read.turn().claim(name, args)) throw ReadAccess.denied();
                                var gate = new ReadDispatchGate(trace.stages(), () -> read.turn().permits(name, args)
                                        && authorization.allows(current, access, policy));
                                return dispatch.execute(current, scope, name, args, new ToolCallTrace.Scoped(trace, gate),
                                        invocation, Set.of(access.key()), access.skill().range(), access.skill().id());
                            }
                            return dispatch.execute(current, scope, name, args, trace, invocation, fixedAllowed,
                                    fixedRange, fixedSkill);
                        }
                    });
                    return new Request(visible, read == null ? executor :
                            new com.autovoice.server.agentloop.ReadTurn.Scoped(executor, read.turn()), fixedPrompt.isBlank() && defaultPrompt != null
                            ? defaultPrompt : fixedPrompt, lease::close,
                            fixedDecision != null && "llm".equals(scope) ? 0.0 : null);
                } catch (RuntimeException | Error e) {
                    lease.close();
                    throw e;
                }
            }
        };
    }

    private record ReadView(List<FunctionTool> tools, Map<String, ReadAccess> owners, VerifiedReadTurn turn) {}

    private ReadView readView(RegistrySnapshot current, String input, SessionContext context, String explicitSkill,
                              ToolCapability.Invocation invocation, SkillRouter.Decision decision, ReadPolicy policy,
                              List<FunctionTool> original) {
        if (explicitSkill != null && !explicitSkill.isBlank()
                || invocation != null && invocation.requestedSystemTool().isPresent()) return null;
        if (context != null) {
            var attrs = context.attrs();
            if (attrs.get("businessContext") != null || Boolean.TRUE.equals(attrs.get("reactInputRewritten"))
                    || Boolean.TRUE.equals(attrs.get("chatEvent"))) return null;
            for (String attr : List.of("explicitSkillId", "skillId", "explicitRange", "skillRange"))
                if (!Objects.toString(attrs.get(attr), "").isBlank()) return null;
        }
        var p = current.platform();
        var ctx = routeContext(current, input, context, explicitSkill);
        var routes = SkillRoutingPolicy.fromManifest(p.skills(), p.routes());
        // A short city after a combined clarification has no single previous range.
        // The prior utterance can only narrow this request to a tool-free clarification.
        if (policy.independentReads() && "no_match".equals(decision.reason()) && ctx.contextValid()
                && ReadQuestionMatcher.cityOnly(input) && ReadQuestionMatcher.match(ctx.previousInput(), ctx, routes)
                .filter(prior -> prior.dateOffset() >= 0 && prior.cities().isEmpty()
                        && (prior.condition() == null || policy.weekdayCondition())).isPresent()) {
            return withoutTools("请说完整问题，例如“查杭州明天的天气”。", policy);
        }
        var q = ReadQuestionMatcher.match(input, ctx, routes).orElse(null);
        boolean scoped = q == null && !policy.observe();
        if (scoped) q = ReadQuestionMatcher.dateWithoutWeather(input, ctx, routes, decision)
                .or(() -> ReadQuestionMatcher.scopedWeather(input, ctx, routes, decision)).orElse(null);
        if (q == null) {
            String restriction = ReadQuestionMatcher.restriction(input, ctx, decision, policy);
            return restriction == null ? null : withoutTools(restriction, policy);
        }
        if (q.condition() != null && !policy.weekdayCondition()) return null;
        // If the pair cannot be bound, never fall back to an unconditional weather grant.
        ReadView fallback = null;
        if (q.dateOnly()) fallback = new ReadView(List.of(), Map.of(),
                new VerifiedReadTurn(q, List.of(), policy.clock().instant(), false, ignored -> false));
        else if (scoped) fallback = withoutTools("暂时无法查询指定城市的天气。", policy);
        else if (q.condition() != null) fallback = withoutTools("暂时无法核实星期，是否要直接查天气？", policy);
        boolean pair = q.dateOffset() >= 0 && !q.dateOnly();
        if (pair) {
            if (!policy.independentReads() || !("no_match".equals(decision.reason())
                    || ReadQuestionMatcher.dateAndWeather(decision))) return fallback;
        } else if (!scoped && !(decision.business() && "weather".equals(decision.range()) && "explicit_target".equals(decision.reason()))
                && !(q.needsMetric() && "no_match".equals(decision.reason()))) return null;
        var available = availableTools(current, "llm");
        Map<String, ReadAccess> bindings = new LinkedHashMap<>();
        var ranges = pair ? List.of("datetime", "weather") : List.of(q.dateOnly() ? "datetime" : "weather");
        for (String range : ranges) {
            var access = ReadAccess.bind(p, available, range, policy);
            if (access == null || !access.matches(current, policy) || !authorization.allows(current, access, policy))
                return fallback;
            bindings.put(access.tool().name(), access);
        }
        var raw = bindings.values().stream().map(ReadAccess::tool).toList();
        if (!injector.inject(raw).equals(raw) || original.stream().anyMatch(t ->
                SelectorToolInjector.GET.equals(t.name()) || SelectorToolInjector.EXECUTE.equals(t.name()))) return fallback;
        var tools = ToolSchemaCompactor.compact(raw);
        var owners = Map.copyOf(bindings);
        var weather = owners.get(ReadEvidence.W);
        var turn = new VerifiedReadTurn(q, tools, policy.clock().instant(), policy.observe(),
                name -> owners.containsKey(name) && authorization.allows(current, owners.get(name), policy),
                weather != null && policy.dayNightForecasts().contains(weather.source())
                        ? ReadEvidence.ForecastFormat.DAY_NIGHT : ReadEvidence.ForecastFormat.DAILY);
        return new ReadView(tools, owners, turn);
    }

    private static ReadView withoutTools(String reply, ReadPolicy policy) {
        return new ReadView(List.of(), Map.of(), new VerifiedReadTurn(Questions.withoutTools(reply),
                List.of(), policy.clock().instant(), false, ignored -> false));
    }

    private List<FunctionTool> applyInjector(RegistrySnapshot current, List<FunctionTool> selected) {
        // Filtering happens before the dynamic injector; the selector only sees this list.
        return ToolSchemaCompactor.compact(injector.inject(List.copyOf(selected)));
    }

    private SkillRequestAssembler.Request assembleChat(RegistrySnapshot current, String defaultPrompt) {
        var platform = current.platform();
        var available = availableTools(current, "chat");
        return SkillRequestAssembler.assemble("chat", "", null, platform.businessPrompt(), platform.chatPrompt(),
                defaultPrompt, platform.skills(), platform.routes(), platform.grants(), platform.chatSources(), available);
    }

    private SkillRequestAssembler.Request assembleBusiness(RegistrySnapshot current, String input,
                                                            SessionContext context, String defaultPrompt,
                                                            String explicitSkill) {
        var platform = current.platform();
        var available = availableTools(current, "llm");
        var routeContext = routeContext(current, input, context, explicitSkill);
        return SkillRequestAssembler.assemble("llm", input == null ? "" : input, routeContext,
                platform.businessPrompt(), "", defaultPrompt, platform.skills(), platform.routes(),
                platform.grants(), platform.sources(), available);
    }

    private static SkillRouter.Context routeContext(RegistrySnapshot current, String input,
                                                    SessionContext context, String explicitSkill) {
        if (context != null && context.attrs().get(SkillRequestAssembler.ROUTE_CONTEXT_ATTR) instanceof SkillRouter.Context c)
            return c;
        String conversation = "";
        String previousConversation = "";
        String previousInput = "";
        if (context != null) {
            Object conv = context.attrs().get("conversationId");
            conversation = conv != null ? String.valueOf(conv) : Objects.toString(context.sessionId(), "");
            previousConversation = conversation;
            if (context.attrs().get(RequestMemory.FIELD) instanceof RequestMemory memory) {
                previousConversation = memory.conversationId();
                if (!memory.turns().isEmpty()) previousInput = memory.turns().get(memory.turns().size() - 1).userText();
            } else {
                var turn = TurnContext.from(context);
                if (turn != null && !turn.history().isEmpty())
                    previousInput = turn.history().get(turn.history().size() - 1).user();
            }
        }
        String previousRange = "";
        if (!previousInput.isBlank()) {
            var matchers = SkillRoutingPolicy.fromManifest(current.platform().skills(), current.platform().routes());
            var prior = SkillRoutingPolicy.route(previousInput, new SkillRouter.Context(previousConversation,
                    previousConversation, "", false, "", false, false, null, null, List.of()), matchers);
            previousRange = prior.business() ? prior.range() : "";
        }
        boolean contextValid = !previousInput.isBlank() && !conversation.isBlank()
                && conversation.equals(previousConversation);
        String explicitRange = null;
        String skillId = explicitSkill != null && !explicitSkill.isBlank() ? explicitSkill : null;
        if (skillId == null && context != null) {
            Object attr = context.attrs().get("explicitSkillId");
            if (attr == null) attr = context.attrs().get("skillId");
            if (attr != null && !String.valueOf(attr).isBlank()) skillId = String.valueOf(attr);
        }
        if (skillId != null) {
            var skill = current.platform().skill(skillId).orElse(null);
            if (skill != null) explicitRange = skill.range();
        }
        if (explicitRange == null && context != null) {
            Object attr = context.attrs().get("explicitRange");
            if (attr == null) attr = context.attrs().get("skillRange");
            if (attr != null && SkillRouter.isSupportedRange(String.valueOf(attr)))
                explicitRange = SkillRouter.normalizeRange(String.valueOf(attr));
        }
        var invocation = ToolCapability.Invocation.from(context);
        boolean chatEvent = context != null && Boolean.TRUE.equals(context.attrs().get("chatEvent"));
        return new SkillRouter.Context(conversation, previousConversation, previousRange, contextValid,
                previousInput, invocation != null && invocation.requestedSystemTool().isPresent(),
                chatEvent, explicitRange, skillId, List.of());
    }

    private static Map<String, FunctionTool> availableTools(RegistrySnapshot current, String scope) {
        Map<String, FunctionTool> result = new LinkedHashMap<>();
        if (!current.managed()) return result;
        var sources = "chat".equals(scope) ? current.platform().chatSources() : current.platform().sources();
        for (var source : sources) {
            if (!source.connected() || !scope.equals(source.scope())) continue;
            if (DeviceActionCatalog.KIND.equals(source.effectiveKind())) {
                for (var tool : source.tools()) {
                    String key = source.id() + "/" + tool.name();
                    if (current.driftedTools().contains(key)) continue;
                    if (!DeviceActionCatalog.matches(source.id(), tool)) continue;
                    result.put(key, tool);
                }
                continue;
            }
            var session = current.sessions().get(source.id());
            if (session == null) continue;
            for (var tool : source.tools()) {
                String key = source.id() + "/" + tool.name();
                if (current.driftedTools().contains(key)) continue;
                var discovered = session.tools().get(tool.name());
                if (discovered == null) continue;
                if (!Objects.equals(discovered.description(), tool.description())
                        || !Objects.equals(discovered.parametersJson(), tool.parametersJson())) continue;
                result.put(key, tool);
            }
        }
        return result;
    }

    static List<FunctionTool> rawToolSpecs(RegistrySnapshot current, String scope, Set<String> allowed) {
        return McpToolSearchSupport.rawToolSpecs(current, scope, allowed, RequestToolProjector::availableTools);
    }

    static String ownerKey(String scope, String toolName) {
        return scope + "\u0000" + toolName;
    }
}
