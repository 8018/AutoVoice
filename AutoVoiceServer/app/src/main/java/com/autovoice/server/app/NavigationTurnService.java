package com.autovoice.server.app;
import com.autovoice.server.contracts.tools.ToolCallTrace;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.businesscatalog.speech.OperationSink;

import com.autovoice.server.businesscatalog.BusinessTurn;

import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.server.businesscatalog.TurnMessages;
import com.autovoice.server.contracts.tools.FunctionTool.ToolCapability;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure;

import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.skill.*;
import com.autovoice.server.gateway.GatewayCodec;
import com.autovoice.protocol.navigation.NavigationWire;
import com.autovoice.server.navigation.NavigationQueries;
import com.autovoice.server.navigation.NavigationQuery;
import com.autovoice.server.navigation.NavigationQueries.Resolution;
import com.autovoice.server.navigationmodel.NavigationRequestContext;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Clock;
import com.autovoice.server.app.NavigationSnapshotStore.Snapshot;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Read-only online navigation. No server task, device selection or execution authority is stored here. */
public final class NavigationTurnService implements NavigationTurns {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern DEVICE_INPUT = Pattern.compile(
            "(?:第?[一二三四五12345两](?:个|家|条|站|项)?|确认|好[的啊]?|去这里|选这个|开始导航|不用导航了?|取消|结束导航|不要去第.*)[。！？]?");
    private static final Pattern CONDITIONAL = Pattern.compile("营业中|正在营业|还开着|现在开门|24小时|充电规划|沿途充电|剩余电量|续航|补能|可用充电桩");
    private static final Pattern CLAIM = Pattern.compile("(?:已|为您|为你|正在|马上).{0,12}(?:导航|启动地图)"
            + "|导航.{0,6}(?:已(?:经)?(?:启动|开始|开启)|(?:启动|开始|开启)(?:成功|了))"
            + "|(?:启动|开始|开启)导航(?:成功|了)");
    private static final String CHECK = "没有可确认的候选地点，请重新说出目的地。";
    private static final String RETRY = "暂时没能生成候选地点。请按行驶顺序说，例如先去学校，再去超市。";
    private static final String LIMITED = "当前无法复核这些条件，请重新查询，暂不能据此导航。";

    private final McpSkillRegistry registry;
    private final AgentExecutionRuntime runtime;
    private final NavigationSnapshotStore<TrustedResolution> snapshots;
    private final java.util.function.BooleanSupplier enabled;
    private final Predicate<String> needsVerification;
    private final Verifier verifier;
    private final NavigationEvidenceService evidenceService;

    public enum Review { VALID, CHANGED, EXPIRED, UNAVAILABLE }
    /** Called after the session, source lease, expiry and complete ordered candidate set have matched. */
    @FunctionalInterface
    public interface Verifier {
        Review verify(Connection connection, String digest, long version, Resolution resolution,
                      List<String> stopIds, List<String> evidenceRefs);
    }

    public NavigationTurnService(boolean enabled, McpSkillRegistry registry, AgentExecutionRuntime runtime, Clock clock) {
        this(enabled,registry,runtime,clock,text -> false,(c,d,v,r,s,e) -> Review.UNAVAILABLE);
    }

    public NavigationTurnService(boolean enabled, McpSkillRegistry registry, AgentExecutionRuntime runtime,
                                 Clock clock, Predicate<String> needsVerification, Verifier verifier) {
        this(enabled, registry, runtime, clock, needsVerification, verifier, null);
    }

    NavigationTurnService(boolean enabled, McpSkillRegistry registry, AgentExecutionRuntime runtime,
                          Clock clock, Predicate<String> needsVerification, Verifier verifier,
                          NavigationEvidenceService evidenceService) {
        this(() -> enabled,registry,runtime,clock,needsVerification,verifier,evidenceService);
    }

    NavigationTurnService(java.util.function.BooleanSupplier enabled, McpSkillRegistry registry,
                          AgentExecutionRuntime runtime, Clock clock, Predicate<String> needsVerification,
                          Verifier verifier, NavigationEvidenceService evidenceService) {
        this.evidenceService = evidenceService;
        this.enabled = enabled;
        this.registry = registry;
        this.runtime = runtime;
        this.snapshots = new NavigationSnapshotStore<>(clock);
        this.needsVerification = needsVerification;
        this.verifier = verifier;
    }

    @Override public boolean available() {
        return enabled.getAsBoolean() && registry.currentSnapshot().capability(NavigationCapability.Bound.class)
                .flatMap(NavigationCapability.Bound::tool).isPresent();
    }

    private record AdoptableTurn(Connection connection, Input input, StageGate gate) {}
    private record TrustedResolution(Resolution resolution, String arguments, long version, String digest,
                                     NavigationEvidenceService.Review review) {
        TrustedResolution(Resolution resolution, String arguments, long version, String digest) {
            this(resolution, arguments, version, digest, null);
        }
    }

    @Override public CompletableFuture<Reply> complete(SessionContext context, String text, String utteranceId,
                                                        LlmProvider model) {
        return complete(context, text, utteranceId, model, StageGate.OPEN);
    }

    @Override public CompletableFuture<Reply> complete(SessionContext context, String text, String utteranceId,
                                                        LlmProvider model, StageGate gate) {
        if (!gate.tryStart()) return OperationSink.revoked();
        var connection = NavigationTurns.connection(context);
        if (connection == null && context.attrs().get(READ_ONLY) == this)
            return resolve(null,context,text,utteranceId,model);
        if (connection == null || connection.service() != this
                || !(context.attrs().get(INPUT) instanceof Input input)
                || !connection.sessionId().equals(context.attrs().getOrDefault("transportSessionId",context.sessionId())))
            return CompletableFuture.failedFuture(new IllegalArgumentException("missing negotiated navigation context"));
        return resolve(new AdoptableTurn(connection,input,gate),context,text,utteranceId,model);
    }

    private CompletableFuture<Reply> resolve(AdoptableTurn turn, SessionContext context, String text,
                                              String utteranceId, LlmProvider model) {
        var snapshot = BusinessTurn.from(context);
        if (turn != null && snapshot != null && Boolean.TRUE.equals(context.attrs().get(BusinessTurn.EDIT))
                && TurnMessages.deviceNavigationAnswer(snapshot, utteranceId, text))
            return CompletableFuture.completedFuture(Reply.ofText(CHECK));
        if (turn != null && turn.input().base() != null && (DEVICE_INPUT.matcher(text.strip()).matches()
                || (NavigationWire.REFINE_EXPECTATION_PREFIX + turn.input().base().revision())
                        .equals(turn.input().expectationId())))
            return CompletableFuture.completedFuture(Reply.ofText(CHECK));
        if (restricted(text)) {
            if (NavigationEditParser.editingPlace(context, text)) return CompletableFuture.completedFuture(Reply.ofText(LIMITED));
            if (turn == null || evidenceService == null) return CompletableFuture.completedFuture(Reply.ofText(LIMITED));
            var source = registry.currentSnapshot();
            try {
                return evidenceService.prepare(context, text).orTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                        .thenApply(offer -> {
                            if (offer == null || registry.currentSnapshot() != source) return Reply.ofText(LIMITED);
                            var read = new TrustedResolution(offer.resolution(), "", source.version(),
                                    RuntimeManifest.sha256(text), offer.review());
                            return Reply.ofNavigation(finish(turn,read));
                        }).exceptionally(error -> Reply.ofText(LIMITED));
            } catch (RuntimeException failure) {
                return CompletableFuture.completedFuture(Reply.ofText(LIMITED));
            }
        }

        var invocation = new Invocation(context,text);
        var source = model.chat(text,context.withAttr(ToolCapability.Invocation.ATTR,invocation),utteranceId);
        var output = source.thenApply(reply -> {
            var read = invocation.trusted;
            if (read != null && !invocation.ambiguous) {
                if (registry.currentSnapshot().version() != read.version()) return Reply.ofText(LIMITED);
                return turn == null ? readOnly(read.resolution()) : Reply.ofNavigation(finish(turn,read));
            }
            if (invocation.attempted.get())
                return Reply.ofText(NavigationEditParser.editingPlace(context, text) ? "请只说这次要添加或替换的新地点。" : RETRY);
            if (reply.navigation() != null || reply.dialogue() != null
                    || reply.intent() != null && "navigation".equals(reply.intent().domain())
                    || CLAIM.matcher(Objects.toString(reply.speakText(),"")).find())
                return Reply.ofText(CHECK);
            return reply;
        });
        output.whenComplete((value,error) -> { if (output.isCancelled()) source.cancel(true); });
        return output;
    }

    private static Reply readOnly(Resolution resolution) {
        if (resolution.stops().size() != 1)
            return Reply.ofText("当前连接不支持确认多站行程，请在设备上查看。");
        var places = resolution.stops().getFirst().result().places();
        if (places.isEmpty()) return Reply.ofText("未找到可展示的地点，请补充目的地。");
        String names = String.join("、",places.stream().map(p -> p.name()).toList());
        return Reply.ofText("查到" + names + "。如需导航，请在设备上确认。");
    }

    private boolean restricted(String text) {
        try { return CONDITIONAL.matcher(text).find() || needsVerification.test(text); }
        catch (RuntimeException unavailable) { return true; }
    }

    private final class Invocation implements com.autovoice.server.llm.TerminalToolInvocation {
        private final SessionContext context;
        private final String text;
        private final AtomicBoolean attempted = new AtomicBoolean();
        private volatile boolean ambiguous;
        private volatile TrustedResolution trusted;

        Invocation(SessionContext context, String text) { this.context = context; this.text = text; }

        @Override public Optional<String> requestedSystemTool() {
            return NavigationEditParser.editingPlace(context, text) ? Optional.of(NavigationRequestContext.RESOLVE_TOOL) : Optional.empty();
        }

        @Override public String arguments(String name, String raw) {
            return NavigationRequestContext.bind(name,raw,context,text);
        }

        @Override public String execute(ToolCapability.Binding binding, long version, String arguments, ToolCallTrace trace) {
            if (!(binding instanceof NavigationCapability.Bound bound)) return binding.execute(arguments,trace);
            if (!attempted.compareAndSet(false,true)) {
                ambiguous = true;
                throw new ToolFailure("请一次提供完整行程。");
            }
            try {
                var args = JSON.readTree(arguments);
                if (args.has("chargingPlan")) throw new ToolFailure(LIMITED);
                for (var filter : args.path("constraints"))
                    if (filter.has("openNow") || filter.has("feature")) throw new ToolFailure(LIMITED);
                boolean edit = NavigationEditParser.editingPlace(context, text);
                if (edit) {
                    if (args instanceof ObjectNode object) NavigationEditParser.bindBeforeTarget(object, text);
                    var stops = args.path("destinations");
                    String name = stops.path(0).asText("").replaceAll("\\s+", "");
                    if (!stops.isArray() || stops.size() != 1 || name.isBlank()
                            || !NavigationEditParser.matchesNewPlace(text, name))
                        throw new ToolFailure("请只提供一个新的地点。");
                }
                // Device owns the operation. Keep the original transcript for the client and
                // bind only a read-only place search here, never an inferred route or preference.
                if (edit && args instanceof ObjectNode object) {
                    object.remove("routePreviewPreference");
                    arguments = object.toString();
                }
                var resolution = bound.query(edit ? "" : text, arguments, trace);
                trusted = new TrustedResolution(resolution,arguments,version,
                        RuntimeManifest.sha256(text + "\0" + arguments));
                // The loop terminates on this invocation. Never return coordinates to the model.
                return "{\"status\":\"resolved\"}";
            } catch (IOException | IllegalArgumentException failure) {
                throw new ToolFailure("请确认目的地和行程条件。");
            }
        }

        @Override public Optional<Reply> terminal() {
            return attempted.get() ? Optional.of(Reply.ofText(CHECK)) : Optional.empty();
        }
    }

    private Reply.NavigationProposal finish(AdoptableTurn turn, TrustedResolution read) {
        return publish(turn,read,read.resolution().stops(),snapshots.deadline());
    }

    private Reply.NavigationProposal publish(AdoptableTurn turn, TrustedResolution read, List<NavigationQueries.Stop> stops, Instant expires) {
        String ref = UUID.randomUUID().toString();
        var query = read.resolution().query();
        var proposal = new Reply.NavigationProposal(turn.input().turnId(),turn.input().base(),"RESOLVED",query.purpose().name(),
                query.preferences().stream().sorted().map(Enum::name).toList(),
                query.requirements().stream().sorted().map(Enum::name).toList(),ref,
                stops.stream().map(NavigationTurnService::wireStop).toList());
        snapshots.publish(ref, turn.connection(), read, expires, turn.gate());
        return proposal;
    }

    private static Map<String,Object> wireStop(NavigationQueries.Stop stop) {
        var result = stop.result();
        if (result.savedRef() != null) return Map.of("stopId",stop.id(),"savedRef",result.savedRef());
        if (result.places().isEmpty()) return Map.of("stopId",stop.id(),"missing",stop.query().name());
        var candidates = result.places().stream().map(p -> Map.of(
                "id",candidateId(p.evidenceRef()),"name",p.name(),"evidenceRef",p.evidenceRef(),
                "point",Map.of("crs",p.crs(),"lat",p.lat(),"lon",p.lon()))).toList();
        return Map.of("stopId",stop.id(),"candidates",candidates);
    }

    private static String candidateId(String evidenceRef) {
        return RuntimeManifest.sha256("candidate/" + evidenceRef);
    }

    // Interrupt SDK waits and rate-limit sleeps as well as cancelling registered HTTP calls.
    // FutureTask confines interruption to this invocation even when the pool reuses the worker.
    static <T> CompletableFuture<T> submitRead(AgentExecutionRuntime runtime, StageGate gate,
                                                java.util.concurrent.Callable<T> read) {
        return runtime.submitToolRead(() -> {
            var task = new java.util.concurrent.FutureTask<>(read);
            try (var registration = gate.onCancel(() -> task.cancel(true))) {
                gate.start();
                task.run();
                return task.get();
            }
        });
    }

    @Override public CompletableFuture<Map<String,Object>> query(Connection connection, Map<String,Object> request) {
        return query(connection, request, StageGate.OPEN);
    }

    @Override public CompletableFuture<Map<String,Object>> query(Connection connection, Map<String,Object> request,
                                                                  StageGate gate) {
        gate.start();
        var input = GatewayCodec.navigationInput("navigation_query",request);
        if (connection.service() != this || !connection.sessionId().equals(request.get("sessionId")))
            return CompletableFuture.failedFuture(new IllegalArgumentException("wrong navigation session"));
        var snapshot = snapshots.find(connection, (String) request.get("queryRef"));
        if (snapshot == null)
            return CompletableFuture.completedFuture(response(request,Review.EXPIRED));
        return submitRead(runtime, gate, () -> lookup(new AdoptableTurn(connection,input,gate),snapshot,request))
                .exceptionally(error -> response(request,Review.UNAVAILABLE));
    }

    private Map<String,Object> lookup(AdoptableTurn turn, Snapshot<TrustedResolution> snapshot, Map<String,Object> request) throws IOException {
        turn.gate().start();
        var read = snapshot.read();
        var source = registry.currentSnapshot();
        if (source.version() != read.version()) return response(request,Review.CHANGED);
        if (snapshots.expired(snapshot)) return response(request,Review.EXPIRED);
        var ids = strings(request,"stopIds");
        var stops = read.resolution().stops().stream().filter(s -> ids.contains(s.id())).toList();
        if (!ids.equals(stops.stream().map(NavigationQueries.Stop::id).toList())) return response(request,Review.CHANGED);
        Map<String,Object> result;
        try (var lease = source.acquire()) {
            if ("REFINE".equals(request.get("action"))) {
                if (stops.size() != 1 || read.review() != null) return response(request,Review.UNAVAILABLE);
                var bound = source.capability(NavigationCapability.Bound.class).orElseThrow();
                result = refine(turn,snapshot,request,bound,stops.getFirst());
            } else {
                var required = read.resolution().stops().stream().filter(s -> s.result().savedRef() == null)
                        .map(NavigationQueries.Stop::id).toList();
                if (!ids.equals(required)) return response(request,Review.CHANGED);
                var candidates = strings(request,"candidateIds");
                var evidence = strings(request,"evidenceRefs");
                for (int i=0; i<stops.size(); i++) {
                    String ref = evidence.get(i);
                    if (!candidateId(ref).equals(candidates.get(i))
                            || stops.get(i).result().places().stream().noneMatch(p -> p.evidenceRef().equals(ref)))
                        return response(request,Review.CHANGED);
                }
                var review = read.review() == null
                        ? verifier.verify(turn.connection(),read.digest(),read.version(),read.resolution(),ids,evidence)
                        : Review.valueOf(read.review().check(evidence).name());
                result = response(request,review);
                if (review == Review.VALID) result.put("evidenceRefs",evidence);
            }
        }
        if (snapshots.expired(snapshot)) return response(request,Review.EXPIRED);
        return source == registry.currentSnapshot() ? result : response(request,Review.CHANGED);
    }

    private Map<String,Object> refine(AdoptableTurn turn, Snapshot<TrustedResolution> snapshot, Map<String,Object> request,
                                      NavigationCapability.Bound bound, NavigationQueries.Stop stop) throws IOException {
        String raw = (String)request.get("refinement");
        if (restricted(raw)) return response(request,Review.UNAVAILABLE);
        String replacement = NavigationQuery.refinementName(raw);
        if (!raw.equals(replacement) && restricted(replacement)) return response(request,Review.UNAVAILABLE);
        var previous = snapshot.read();
        var original = previous.resolution();
        int index = original.stops().indexOf(stop);
        var args = (ObjectNode)JSON.readTree(previous.arguments());
        // The resolved visit order may differ from the model's destination-first arguments.
        // Bind the filter to the actual stop and preserve the order for subsequent refinements.
        var names = args.putArray("destinations");
        args.remove("constraints");
        for (var visit : original.stops()) names.add(visit.query().name());
        if (original.stops().stream().anyMatch(s -> !s.query().filterKey().isEmpty())) {
            var filters = args.putArray("constraints");
            for (var visit : original.stops()) {
                var key = visit.query().filterKey();
                filters.add(key.isEmpty() ? JSON.createObjectNode() : JSON.readTree(key));
            }
        }
        var partial = args.deepCopy();
        partial.putArray("destinations").add(replacement);
        if (args.has("constraints")) partial.putArray("constraints").add(args.path("constraints").get(index));
        var searched = bound.query(replacement, partial.toString(),
                new ToolCallTrace.Scoped(ToolCallTrace.NONE, turn.gate())).stops().getFirst();
        var revised = new NavigationQueries(q -> searched.result()).refine(original,stop.id(),replacement);
        args.withArray("destinations").set(index,JSON.getNodeFactory().textNode(replacement));
        var read = new TrustedResolution(revised,args.toString(),previous.version(),
                RuntimeManifest.sha256(previous.digest() + "\0" + args));
        var result = response(request,Review.VALID);
        result.put("resolution",publish(turn,read,List.of(revised.stops().get(index)),snapshot.expires()));
        return result;
    }

    private static List<String> strings(Map<String,Object> request,String field) {
        return ((List<?>)request.get(field)).stream().map(String.class::cast).toList();
    }

    private static Map<String,Object> response(Map<String,Object> request, Review status) {
        var result = new LinkedHashMap<String,Object>();
        for (String key : List.of("sessionId","navigationContext","queryRef","action","operationId"))
            result.put(key,request.get(key));
        result.put("status",status.name());
        return result;
    }
}
