package com.autovoice.server.businesscatalog;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.contracts.tools.FunctionTool;

import com.autovoice.server.contracts.*;

import java.util.List;

/** Compact built-in terminal tool definitions shared by classic and Omni model adapters. */
public final class VehicleAgentTools {
    // BEGIN generated operations
    public static final String CAR_CONTROL = "car_control";
    private static final String CAR_DESCRIPTION = "控制车窗";
    private static final ToolExecutionTraits CAR_TRAITS = ToolExecutionTraits.APPROVED_COMMIT;
    private static final String CAR_SCHEMA = """
            {"type":"object","properties":{
             "domain":{"type":"string","enum":["window"]},
             "action":{"type":"string","enum":["power_on","power_off"]}},"required":["domain","action"]}
            """;
    // END generated operations

    public static final String NAVIGATE = "navigate";
    public static final String EXIT_DIALOGUE = "exit_dialogue";
    public static final String PLAN_TRAVEL = "plan_travel";

    private VehicleAgentTools() {
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper ARGUMENTS =
            new com.fasterxml.jackson.databind.ObjectMapper()
                    .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public record Arguments(String domain, String action, int size) {
        public boolean isEmpty() { return size == 0; }
    }

    public static Arguments arguments(String raw) throws java.io.IOException {
        var args = ARGUMENTS.readTree(raw);
        if (args == null || !args.isObject()) throw new java.io.IOException("invalid tool arguments");
        return new Arguments(args.path("domain").asText(""), args.path("action").asText(""), args.size());
    }

    public static boolean validWindowCommand(Arguments args) {
        String action = args.action();
        return args.size() == 2 && "window".equals(args.domain())
                && ("power_on".equals(action) || "power_off".equals(action));
    }

    public static List<FunctionTool> definitions() {
        // D04:内置终局工具是"已审核提交操作"——模型只产出待执行计划,实际执行在
        // 输出准入层之后的客户端;D07 将其改造为计划生成端口并撤销此批准
        return List.of(
                new FunctionTool(CAR_CONTROL, CAR_DESCRIPTION, CAR_SCHEMA, CAR_TRAITS),
                new FunctionTool(EXIT_DIALOGUE,
                        "仅当用户明确要求退出或结束当前语音对话时调用；不要用于退出导航或其他业务",
                        "{\"type\":\"object\",\"properties\":{}}",
                        ToolExecutionTraits.APPROVED_COMMIT),
                new FunctionTool(PLAN_TRAVEL,
                        "用户询问城市好玩景点、旅游攻略或一日/两日游行程时调用；只识别业务，不生成攻略。不要用于导航到某地点",
                        "{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\",\"minLength\":1,\"maxLength\":30},\"days\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":3}},\"required\":[\"city\",\"days\"]}",
                        ToolExecutionTraits.APPROVED_COMMIT));
    }
}
