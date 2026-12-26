package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.tools.ToolCallTrace;
import com.autovoice.server.contracts.tools.FunctionTool.ToolCapability;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure;
import com.autovoice.server.navigation.NavigationQueries;
import com.autovoice.server.navigationcap.NavigationPoiGateway.PoiRateGate;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.LongSupplier;

import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.candidates;

import com.autovoice.server.navigationcap.NavigationPoiGateway.Sleeper;

/** One model call resolving one or more spoken destinations to navigation-ready coordinates. */
final class NavigationToolFacade {
    static final String NAME = NavigationToolSchema.NAME;
    static final FunctionTool TOOL = NavigationToolSchema.TOOL;
    static final Set<String> SOURCE_TOOLS = NavigationToolSchema.SOURCE_TOOLS;

    private final Map<String, FunctionTool> tools;
    private final ToolCapability.Source caller;
    private final NavigationSearchPolicy policy;
    private final boolean coordinateSearchFallbacks;
    private final LongSupplier nanoTime;
    private final Sleeper sleeper;
    private final PoiRateGate poiRateGate;
    private ChargingInputProvider chargingInputs = ChargingInputProvider.UNAVAILABLE;
    private AttributeInputProvider attributeInputs = AttributeInputProvider.UNAVAILABLE;
    private HubAccessPoints accessPoints;

    void setHubAccessPoints(HubAccessPoints value) { accessPoints = value; }

    NavigationToolFacade(Map<String, FunctionTool> tools, BiFunction<String, String, String> caller) {
        this(tools, caller, System::nanoTime, Thread::sleep);
    }

    NavigationToolFacade(Map<String, FunctionTool> tools, BiFunction<String, String, String> caller,
                         ChargingInputProvider chargingInputs) {
        this(tools, caller);
        this.chargingInputs = Objects.requireNonNull(chargingInputs);
    }

    NavigationToolFacade(Map<String, FunctionTool> tools, BiFunction<String, String, String> caller,
                         AttributeInputProvider attributeInputs) {
        this(tools, caller);
        this.attributeInputs = Objects.requireNonNull(attributeInputs);
    }

    NavigationToolFacade(Map<String, FunctionTool> tools, BiFunction<String, String, String> caller,
                         boolean coordinateSearchFallbacks) {
        this(tools, caller, coordinateSearchFallbacks, NavigationSearchPolicy.DEFAULT);
    }

    NavigationToolFacade(Map<String, FunctionTool> tools, BiFunction<String, String, String> caller,
                         boolean coordinateSearchFallbacks, NavigationSearchPolicy policy) {
        this(tools, (name, args, gate) -> caller.apply(name, args), coordinateSearchFallbacks, policy);
    }

    NavigationToolFacade(Map<String, FunctionTool> tools, ToolCapability.Source caller,
                         boolean coordinateSearchFallbacks, NavigationSearchPolicy policy) {
        this(tools, caller, System::nanoTime, Thread::sleep, new PoiRateGate(),
                coordinateSearchFallbacks, policy);
    }

    NavigationToolFacade(Map<String, FunctionTool> tools, BiFunction<String, String, String> caller,
                         LongSupplier nanoTime, Sleeper sleeper) {
        this(tools, (name, args, gate) -> caller.apply(name, args), nanoTime, sleeper,
                new PoiRateGate(), true, NavigationSearchPolicy.DEFAULT);
    }

    private NavigationToolFacade(Map<String, FunctionTool> tools, ToolCapability.Source caller,
                                 LongSupplier nanoTime, Sleeper sleeper, PoiRateGate gate,
                                 boolean coordinateSearchFallbacks, NavigationSearchPolicy policy) {
        this.policy = policy;
        this.tools = tools;
        this.caller = caller;
        this.coordinateSearchFallbacks = coordinateSearchFallbacks;
        this.nanoTime = nanoTime;
        this.sleeper = sleeper;
        this.poiRateGate = gate;
    }

    String resolve(String argumentsJson) { return resolve(argumentsJson, NavigationTrace.NONE); }

    NavigationQueries.Resolution query(String utterance, String arguments, ToolCallTrace trace) {
        return new NavigationProposalAdapter(this::resolve).query(utterance, arguments, trace);
    }

    String resolve(String argumentsJson, ToolCallTrace trace) {
        return resolve(argumentsJson, trace, false);
    }

    private String resolve(String argumentsJson, ToolCallTrace call, boolean multiStopRequest) {
        var trace = NavigationTrace.from(call.diagnostics());
        var gateway = new NavigationPoiGateway(tools, caller, policy, nanoTime, sleeper, poiRateGate, trace, call.stages());
        var candidates = new NavigationCandidatePolicy(tools, policy, coordinateSearchFallbacks, gateway,
                trace, accessPoints, call.stages());
        var invocation = new NavigationResolution(gateway, trace, candidates, chargingInputs, attributeInputs);
        long started = System.nanoTime();
        trace.arguments("bound", argumentsJson);
        String outcome = "map_error";
        try {
            String result = invocation.resolve(argumentsJson, multiStopRequest);
            outcome = NavigationToolPayloadMapper.outcome(result);
            return result;
        } catch (java.io.IOException error) {
            throw new ToolFailure("invalid resolution result", error);
        } finally {
            trace.finish(outcome, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }
    }

}
