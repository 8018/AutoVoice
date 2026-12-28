package com.autovoice.server.contracts.skill;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;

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

    // BEGIN generated operations
    private static final String CAR_CONTROL = "car_control";
    private static final String CAR_DESCRIPTION = "控制车窗";
    private static final ToolExecutionTraits CAR_TRAITS = ToolExecutionTraits.APPROVED_COMMIT;
    private static final String CAR_SCHEMA = """
            {"type":"object","properties":{"domain":{"type":"string","enum":["window"]},"action":{"type":"string","enum":["power_on","power_off"]}},"required":["domain","action"]}
            """.strip();
    // END generated operations

    private static final List<FunctionTool> VEHICLE_TOOLS = List.of(
            new FunctionTool(CAR_CONTROL, CAR_DESCRIPTION, CAR_SCHEMA, CAR_TRAITS));

    private DeviceActionCatalog() {}

    public static boolean isVehicleSource(String sourceId) {
        return VEHICLE_SOURCE_ID.equals(sourceId);
    }

    public static boolean allowsVehicleBinding(String range, String toolName, long revision) {
        return CAR_CONTROL.equals(range) && revision == VEHICLE_REVISION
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
                        && expected.executionTraits().equals(candidate.executionTraits()))
                .isPresent();
    }

    public static RuntimeManifest.Source vehicleSource() {
        return new RuntimeManifest.Source(VEHICLE_SOURCE_ID, VEHICLE_REVISION, "llm", List.of(),
                VEHICLE_TOOLS, true, List.of(), KIND);
    }
}
