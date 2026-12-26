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

    RequestToolProjector(ToolInjector injector, java.util.function.Supplier<RegistrySnapshot> currentSnapshot,
                         java.util.function.Supplier<Publication> acquire, Dispatch dispatch) {
        this.injector = injector;
        this.currentSnapshot = currentSnapshot;
        this.acquire = acquire;
        this.dispatch = dispatch;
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
                    final String fixedPrompt = prompt == null ? (defaultPrompt == null ? "" : defaultPrompt) : prompt;
                    final Set<String> fixedAllowed = allowed;
                    final SkillRouter.Decision fixedDecision = decision;
                    final String fixedRange = selectedRange;
                    final String fixedSkill = selectedSkill;
                    var executor = McpToolExecutor.traced((name, args, trace) -> {
                        try (var worker = lease.retain()) {
                            return dispatch.execute(current, scope, name, args, trace, invocation, fixedAllowed,
                                    fixedRange, fixedSkill);
                        }
                    });
                    return new Request(visible, executor, fixedPrompt.isBlank() && defaultPrompt != null
                            ? defaultPrompt : fixedPrompt, lease::close,
                            fixedDecision != null && "llm".equals(scope) ? 0.0 : null);
                } catch (RuntimeException | Error e) {
                    lease.close();
                    throw e;
                }
            }
        };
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
