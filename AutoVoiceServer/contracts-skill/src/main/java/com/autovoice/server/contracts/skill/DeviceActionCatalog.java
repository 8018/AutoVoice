package com.autovoice.server.contracts.skill;
import com.autovoice.server.contracts.tools.FunctionTool;

import com.autovoice.server.businesscatalog.VehicleAgentTools;
import com.autovoice.server.contracts.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Trusted built-in device-action tool catalog shared by skill-manager, gateway and isolated evaluation.
 *
 * <p>Device-action tools never execute remote side effects on the gateway; the model produces a
 * structured terminal action plan validated by code before being dispatched to the vehicle.</p>
 */
public final class DeviceActionCatalog {
    public static final String VEHICLE_SOURCE_ID = "builtin-vehicle";
    public static final int VEHICLE_REVISION = 1;
    public static final String KIND = "device_action";

    private static final ObjectMapper CANONICAL = new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    private static final List<FunctionTool> VEHICLE_TOOLS = VehicleAgentTools.definitions().stream()
            .filter(t -> VehicleAgentTools.CAR_CONTROL.equals(t.name()))
            .map(DeviceActionCatalog::canonicalize)
            .toList();

    private DeviceActionCatalog() {}

    private static FunctionTool canonicalize(FunctionTool tool) {
        try {
            String compact = CANONICAL.writeValueAsString(CANONICAL.readTree(tool.parametersJson()));
            return new FunctionTool(tool.name(), tool.description(), compact, tool.executionTraits());
        } catch (IOException e) {
            return tool;
        }
    }

    public static boolean isVehicleSource(String sourceId) {
        return VEHICLE_SOURCE_ID.equals(sourceId);
    }

    public static boolean allowsVehicleBinding(String range, String toolName, long revision) {
        return "car_control".equals(range) && revision == VEHICLE_REVISION
                && find(VEHICLE_SOURCE_ID, toolName).isPresent();
    }

    public static List<FunctionTool> vehicleTools() {
        return VEHICLE_TOOLS;
    }

    public static Optional<FunctionTool> find(String sourceId, String toolName) {
        if (!VEHICLE_SOURCE_ID.equals(sourceId) || toolName == null) return Optional.empty();
        return VEHICLE_TOOLS.stream().filter(t -> t.name().equals(toolName)).findFirst();
    }

    public static boolean matches(String sourceId, FunctionTool candidate) {
        if (candidate == null) return false;
        return find(sourceId, candidate.name())
                .filter(expected -> Objects.equals(expected.description(), candidate.description())
                        && Objects.equals(expected.parametersJson(), candidate.parametersJson())
                        && candidate.executionTraits().approvedOperation())
                .isPresent();
    }

    public static RuntimeManifest.Source vehicleSource() {
        return new RuntimeManifest.Source(VEHICLE_SOURCE_ID, VEHICLE_REVISION, "llm", List.of(),
                VEHICLE_TOOLS, true, List.of(), KIND);
    }
}
