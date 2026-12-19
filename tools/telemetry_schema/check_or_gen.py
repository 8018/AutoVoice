#!/usr/bin/env python3
"""Generate or verify the three telemetry schema bindings using only the stdlib."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys


ROOT = Path(__file__).resolve().parents[2]
SCHEMA_PATH = ROOT / "shared" / "telemetry" / "telemetry-schema.yaml"
TARGETS = {
    "kotlin": ROOT / "AutoVoice/common/src/main/kotlin/com/autovoice/common/telemetry/TelemetrySchemaV2.kt",
    "java": ROOT / "AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/telemetry/TelemetrySchemaV2.java",
    "typescript": ROOT / "AutoVoiceServer/telemetry-web/src/generated/schemaV2.ts",
}


def scalar(text: str):
    text = text.strip()
    if not text:
        return ""
    if text in ("true", "false"):
        return text == "true"
    if text.startswith('"') and text.endswith('"'):
        return json.loads(text)
    if text.startswith("'") and text.endswith("'"):
        return text[1:-1].replace("''", "'")
    try:
        return int(text)
    except ValueError:
        return text


def parse_yaml(text: str):
    """Parse the small block-map/block-list subset used by telemetry-schema.yaml."""
    lines = []
    for raw in text.splitlines():
        if not raw.strip() or raw.lstrip().startswith("#"):
            continue
        indent = len(raw) - len(raw.lstrip(" "))
        if "\t" in raw[:indent]:
            raise ValueError("tabs are not allowed for YAML indentation")
        lines.append((indent, raw.strip()))

    def block(index: int, indent: int):
        if index >= len(lines):
            return None, index
        is_list = lines[index][1].startswith("- ")
        result = [] if is_list else {}
        while index < len(lines):
            current_indent, content = lines[index]
            if current_indent < indent:
                break
            if current_indent > indent:
                raise ValueError("unexpected indentation: " + content)
            if is_list:
                if not content.startswith("- "):
                    break
                item = content[2:].strip()
                if not item:
                    value, index = block(index + 1, indent + 2)
                    result.append(value)
                    continue
                if ":" in item and not item.startswith(("'", '"')):
                    key, rest = item.split(":", 1)
                    mapping = {key.strip(): scalar(rest)}
                    index += 1
                    while index < len(lines) and lines[index][0] > indent:
                        child_indent, child = lines[index]
                        if child.startswith("- ") or ":" not in child:
                            raise ValueError("invalid list mapping: " + child)
                        child_key, child_rest = child.split(":", 1)
                        mapping[child_key.strip()] = scalar(child_rest)
                        index += 1
                    result.append(mapping)
                    continue
                result.append(scalar(item))
                index += 1
            else:
                if content.startswith("- "):
                    break
                if ":" not in content:
                    raise ValueError("expected mapping entry: " + content)
                key, rest = content.split(":", 1)
                key = key.strip()
                if rest.strip():
                    result[key] = scalar(rest)
                    index += 1
                else:
                    value, next_index = block(index + 1, indent + 2)
                    if next_index == index + 1:
                        result[key] = None
                    else:
                        result[key] = value
                    index = next_index
        return result, index

    value, end = block(0, 0)
    if end != len(lines):
        raise ValueError("could not parse schema near line " + str(end + 1))
    return value


def validate(schema: dict):
    errors = []
    if schema.get("schemaVersion") != 2:
        errors.append("schemaVersion must be 2")
    required_lists = [
        "entryTypes", "appFlavors", "domains", "phaseValues", "emitters",
        "privacyLevels", "laneLabels", "stages", "navigationOperations",
        "navigationOutcomes", "sensitiveKeyFragments",
    ]
    for key in required_lists:
        if not isinstance(schema.get(key), list) or not schema[key]:
            errors.append(key + " must be a non-empty list")
    label_maps = {
        "entryTypeLabels": "entryTypes", "appFlavorLabels": "appFlavors",
        "domainLabels": "domains", "navigationOperationLabels": "navigationOperations",
        "navigationOutcomeLabels": "navigationOutcomes",
    }
    for labels, values in label_maps.items():
        mapping = schema.get(labels)
        if not isinstance(mapping, dict):
            errors.append(labels + " must be a map")
        elif set(mapping) != set(schema.get(values, [])):
            errors.append(f"{labels} keys must exactly match {values}")
    stage_ids = []
    for stage in schema.get("stages", []):
        if not isinstance(stage, dict) or not stage.get("id"):
            errors.append("stage entry without id")
            continue
        stage_ids.append(stage["id"])
        lane = stage.get("lane")
        if not isinstance(lane, int) or not 0 <= lane < len(schema.get("laneLabels", [])):
            errors.append("invalid lane on " + stage["id"])
        if stage.get("kind") not in ("span_start", "span_end", "point"):
            errors.append("invalid kind on " + stage["id"])
        if stage.get("emitter") not in schema.get("emitters", []):
            errors.append("invalid emitter on " + stage["id"])
        if stage.get("privacyLevel") not in schema.get("privacyLevels", []):
            errors.append("invalid privacyLevel on " + stage["id"])
        if not stage.get("labelZh"):
            errors.append("missing labelZh on " + stage["id"])
    if len(stage_ids) != len(set(stage_ids)):
        errors.append("duplicate stage ids")
    for values in ("navigationOperations", "navigationOutcomes"):
        if len(schema.get(values, [])) != len(set(schema.get(values, []))):
            errors.append("duplicate values in " + values)
    if errors:
        raise ValueError("; ".join(errors))


def kt_string(value: str) -> str:
    return json.dumps(value, ensure_ascii=False)


def emit_kotlin(schema: dict) -> str:
    lines = [
        "// GENERATED FILE - DO NOT EDIT.",
        "// Source: shared/telemetry/telemetry-schema.yaml",
        "// Regenerate: python -B tools/telemetry_schema/check_or_gen.py",
        "package com.autovoice.common.telemetry",
        "",
        "data class TelemetryStageDefinition(",
        "    val id: String,",
        "    val labelZh: String,",
        "    val lane: Int,",
        "    val kind: String,",
        "    val emitter: String,",
        "    val privacyLevel: String,",
        ")",
        "",
        "object TelemetrySchemaV2 {",
        f"    const val SCHEMA_VERSION: Int = {schema['schemaVersion']}",
    ]
    def str_list(name, values):
        lines.append(f"    val {name}: List<String> = listOf(" + ", ".join(kt_string(v) for v in values) + ")")
    str_list("ENTRY_TYPES", schema["entryTypes"])
    str_list("APP_FLAVORS", schema["appFlavors"])
    str_list("DOMAINS", schema["domains"])
    str_list("PHASES", schema["phaseValues"])
    str_list("EMITTERS", schema["emitters"])
    str_list("PRIVACY_LEVELS", schema["privacyLevels"])
    str_list("LANE_LABELS", schema["laneLabels"])
    str_list("NAVIGATION_OPERATIONS", schema["navigationOperations"])
    str_list("NAVIGATION_OUTCOMES", schema["navigationOutcomes"])
    str_list("SENSITIVE_KEY_FRAGMENTS", schema["sensitiveKeyFragments"])
    lines += ["    val STAGES: List<TelemetryStageDefinition> = listOf("]
    for s in schema["stages"]:
        lines.append(
            "        TelemetryStageDefinition("
            + f"{kt_string(s['id'])}, {kt_string(s['labelZh'])}, {s['lane']}, "
            + f"{kt_string(s['kind'])}, {kt_string(s['emitter'])}, {kt_string(s['privacyLevel'])}),"
        )
    lines += [
        "    )",
        "    val STAGE_BY_ID: Map<String, TelemetryStageDefinition> = STAGES.associateBy { it.id }",
        "    val STAGE_IDS: Set<String> = STAGE_BY_ID.keys",
    ]
    for name, key in (
        ("ENTRY_TYPE_LABELS", "entryTypeLabels"),
        ("APP_FLAVOR_LABELS", "appFlavorLabels"),
        ("DOMAIN_LABELS", "domainLabels"),
        ("NAVIGATION_OPERATION_LABELS", "navigationOperationLabels"),
        ("NAVIGATION_OUTCOME_LABELS", "navigationOutcomeLabels"),
    ):
        lines.append(f"    val {name}: Map<String, String> = mapOf(")
        for k, v in schema[key].items():
            lines.append(f"        {kt_string(k)} to {kt_string(v)},")
        lines.append("    )")
    lines += [
        "    fun normalizeEntryType(value: String?): String =",
        "        value?.takeIf { it in ENTRY_TYPES } ?: \"unknown\"",
        "    fun normalizeFlavor(value: String?): String =",
        "        value?.takeIf { it in APP_FLAVORS } ?: \"unknown\"",
        "    fun normalizeDomain(value: String?): String =",
        "        value?.takeIf { it in DOMAINS } ?: \"unknown\"",
        "}",
        "",
    ]
    return "\n".join(lines)


def java_string(value: str) -> str:
    return json.dumps(value, ensure_ascii=False)


def emit_java(schema: dict) -> str:
    lines = [
        "// GENERATED FILE - DO NOT EDIT.",
        "// Source: shared/telemetry/telemetry-schema.yaml",
        "// Regenerate: python -B tools/telemetry_schema/check_or_gen.py",
        "package com.autovoice.server.contracts.telemetry;",
        "",
        "import java.util.Collections;",
        "import java.util.LinkedHashMap;",
        "import java.util.List;",
        "import java.util.Map;",
        "import java.util.Set;",
        "import java.util.function.Function;",
        "import java.util.stream.Collectors;",
        "",
        "public final class TelemetrySchemaV2 {",
        "    private TelemetrySchemaV2() {}",
        "",
        "    public record StageDef(String id, String labelZh, int lane, String kind, String emitter, String privacyLevel) {}",
        "",
        f"    public static final int SCHEMA_VERSION = {schema['schemaVersion']};",
    ]
    def str_list(name, values):
        lines.append(f"    public static final List<String> {name} = List.of(" + ", ".join(java_string(v) for v in values) + ");")
    str_list("ENTRY_TYPES", schema["entryTypes"])
    str_list("APP_FLAVORS", schema["appFlavors"])
    str_list("DOMAINS", schema["domains"])
    str_list("PHASES", schema["phaseValues"])
    str_list("EMITTERS", schema["emitters"])
    str_list("PRIVACY_LEVELS", schema["privacyLevels"])
    str_list("LANE_LABELS", schema["laneLabels"])
    str_list("NAVIGATION_OPERATIONS", schema["navigationOperations"])
    str_list("NAVIGATION_OUTCOMES", schema["navigationOutcomes"])
    str_list("SENSITIVE_KEY_FRAGMENTS", schema["sensitiveKeyFragments"])
    lines.append("    public static final List<StageDef> STAGES = List.of(")
    for i, s in enumerate(schema["stages"]):
        suffix = "," if i + 1 < len(schema["stages"]) else ""
        lines.append(
            "        new StageDef("
            + f"{java_string(s['id'])}, {java_string(s['labelZh'])}, {s['lane']}, "
            + f"{java_string(s['kind'])}, {java_string(s['emitter'])}, {java_string(s['privacyLevel'])}){suffix}"
        )
    lines += [
        "    );",
        "    public static final Map<String, StageDef> STAGE_BY_ID = Collections.unmodifiableMap(",
        "        STAGES.stream().collect(Collectors.toMap(StageDef::id, Function.identity(),",
        "            (a, b) -> a, LinkedHashMap::new)));",
        "    public static final Set<String> STAGE_IDS = STAGE_BY_ID.keySet();",
    ]
    for name, key in (
        ("ENTRY_TYPE_LABELS", "entryTypeLabels"),
        ("APP_FLAVOR_LABELS", "appFlavorLabels"),
        ("DOMAIN_LABELS", "domainLabels"),
        ("NAVIGATION_OPERATION_LABELS", "navigationOperationLabels"),
        ("NAVIGATION_OUTCOME_LABELS", "navigationOutcomeLabels"),
    ):
        lines.append(f"    public static final Map<String, String> {name} = orderedMap(Map.ofEntries(")
        entries = list(schema[key].items())
        for i, (k, v) in enumerate(entries):
            suffix = "," if i + 1 < len(entries) else ""
            lines.append(f"        Map.entry({java_string(k)}, {java_string(v)}){suffix}")
        lines += ["    ));", ""]
    lines += [
        "    private static Map<String, String> orderedMap(Map<String, String> values) {",
        "        return Collections.unmodifiableMap(new LinkedHashMap<>(values));",
        "    }",
        "",
        "    public static String normalizeEntryType(String value) {",
        "        return value != null && ENTRY_TYPES.contains(value) ? value : \"unknown\";",
        "    }",
        "",
        "    public static String normalizeFlavor(String value) {",
        "        return value != null && APP_FLAVORS.contains(value) ? value : \"unknown\";",
        "    }",
        "",
        "    public static String normalizeDomain(String value) {",
        "        return value != null && DOMAINS.contains(value) ? value : \"unknown\";",
        "    }",
        "}",
        "",
    ]
    return "\n".join(lines)


def ts_string(value: str) -> str:
    return json.dumps(value, ensure_ascii=False)


def emit_typescript(schema: dict) -> str:
    lines = [
        "// GENERATED FILE - DO NOT EDIT.",
        "// Source: shared/telemetry/telemetry-schema.yaml",
        "// Regenerate: python -B tools/telemetry_schema/check_or_gen.py",
        "",
        "export interface TelemetryStageDefinition {",
        "  id: string;",
        "  labelZh: string;",
        "  lane: number;",
        "  kind: \"span_start\" | \"span_end\" | \"point\";",
        "  emitter: string;",
        "  privacyLevel: \"L0\" | \"L1\" | \"L2\";",
        "}",
        "",
        f"export const SCHEMA_VERSION = {schema['schemaVersion']} as const;",
    ]
    def arr(name, values):
        lines.append(f"export const {name} = [")
        for v in values:
            lines.append(f"  {ts_string(v)},")
        lines.append("] as const;")
    arr("ENTRY_TYPES", schema["entryTypes"])
    arr("APP_FLAVORS", schema["appFlavors"])
    arr("DOMAINS", schema["domains"])
    arr("PHASES", schema["phaseValues"])
    arr("EMITTERS", schema["emitters"])
    arr("PRIVACY_LEVELS", schema["privacyLevels"])
    arr("LANE_LABELS", schema["laneLabels"])
    arr("NAVIGATION_OPERATIONS", schema["navigationOperations"])
    arr("NAVIGATION_OUTCOMES", schema["navigationOutcomes"])
    arr("SENSITIVE_KEY_FRAGMENTS", schema["sensitiveKeyFragments"])
    lines.append("export const STAGES: readonly TelemetryStageDefinition[] = [")
    for s in schema["stages"]:
        lines.append(
            "  { "
            + f"id: {ts_string(s['id'])}, labelZh: {ts_string(s['labelZh'])}, lane: {s['lane']}, "
            + f"kind: {ts_string(s['kind'])}, emitter: {ts_string(s['emitter'])}, privacyLevel: {ts_string(s['privacyLevel'])}"
            + " },"
        )
    lines += [
        "];",
        "export const STAGE_BY_ID: Readonly<Record<string, TelemetryStageDefinition>> =",
        "  Object.fromEntries(STAGES.map((stage) => [stage.id, stage]));",
    ]
    for name, key in (
        ("ENTRY_TYPE_LABELS", "entryTypeLabels"),
        ("APP_FLAVOR_LABELS", "appFlavorLabels"),
        ("DOMAIN_LABELS", "domainLabels"),
        ("NAVIGATION_OPERATION_LABELS", "navigationOperationLabels"),
        ("NAVIGATION_OUTCOME_LABELS", "navigationOutcomeLabels"),
    ):
        lines.append(f"export const {name}: Readonly<Record<string, string>> = {{")
        for k, v in schema[key].items():
            lines.append(f"  {ts_string(k)}: {ts_string(v)},")
        lines.append("};")
    lines += [
        "export function stageLabel(stage: string): string {",
        "  return STAGE_BY_ID[stage]?.labelZh ?? stage;",
        "}",
        "",
        "export function stageLane(stage: string): number {",
        "  return STAGE_BY_ID[stage]?.lane ?? 0;",
        "}",
        "",
    ]
    return "\n".join(lines)


def main(argv=None) -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true", help="fail if generated files differ")
    parser.add_argument("--schema", type=Path, default=SCHEMA_PATH)
    args = parser.parse_args(argv)
    try:
        schema = parse_yaml(args.schema.read_text(encoding="utf-8"))
        validate(schema)
    except (OSError, ValueError) as exc:
        print(f"telemetry schema error: {exc}", file=sys.stderr)
        return 2
    outputs = {
        "kotlin": emit_kotlin(schema),
        "java": emit_java(schema),
        "typescript": emit_typescript(schema),
    }
    differences = []
    for key, text in outputs.items():
        target = TARGETS[key]
        current = target.read_text(encoding="utf-8") if target.exists() else None
        if current != text:
            differences.append(str(target.relative_to(ROOT)))
            if not args.check:
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(text, encoding="utf-8", newline="\n")
    if args.check and differences:
        print("schema bindings out of date: " + ", ".join(differences), file=sys.stderr)
        return 1
    print(json.dumps({
        "schemaVersion": schema["schemaVersion"],
        "stages": len(schema["stages"]),
        "navigationOperations": len(schema["navigationOperations"]),
        "navigationOutcomes": len(schema["navigationOutcomes"]),
        "mode": "check" if args.check else "generate",
        "changed": differences,
    }, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
