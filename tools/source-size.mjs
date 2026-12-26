import fs from "node:fs";
import path from "node:path";
import { createHash } from "node:crypto";

// Imported RNNoise tables and SIMD header. Only the audited upstream bytes qualify.
// A changed file is measured like any other source, even under the same name.
const upstream = new Map([
  ["AutoVoice/engine/audio-frontend-legacy/src/main/cpp/vec_avx.h",
    "8fb02f2f54822e8bf0189c2ccd7e9071d7654d4c0630e2a6a6b15a3accfa7ac2"],
  ["AutoVoice/engine/audio-frontend-legacy/src/main/cpp/rnnoise_tables.c",
    "f81353479c6f8912755a4cf5838590c36ba2c523a4a438e4f949743fb4945623"],
  ["AutoVoice/engine/audio-frontend-legacy/src/main/cpp/rnnoise_data.c",
    "522b6a64fded05bf85e58c06206eafe57ce7d94f3af58c725b17628b481d7890"],
]);

// Only prune outputs at the project that generates them. A Java package can also be named build.
function generated(dir, name) {
  const has = file => fs.existsSync(path.join(dir, file));
  if (name === "build") return has("build.gradle.kts") || has("build.gradle");
  if (name === "coverage") return has("package.json");
  return [".git", ".cxx", "node_modules", ".gradle", ".kotlin", ".idea", "__pycache__"].includes(name);
}

function physicalLines(text) {
  if (!text) return 0;
  const breaks = text.match(/\r\n|[\r\n]/g)?.length ?? 0;
  return breaks + (/[\r\n]$/.test(text) ? 0 : 1);
}

function walkSourceFiles(root, dir, out = [], source = false) {
  if (!fs.existsSync(dir)) return out;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    if (dir === root && entry.name === "docs") continue;
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      if (!source && generated(dir, entry.name)) continue;
      walkSourceFiles(root, full, out, source || entry.name === "src");
    } else if (entry.isFile()) {
      const rel = path.relative(root, full).replaceAll("\\", "/");
      if (!/\.(kt|kts|java|groovy|gradle|gn|bat|scala|aidl|ts|tsx|mts|cts|py|js|jsx|mjs|cjs|cpp|cc|cxx|c|h|hpp|hxx|inl|rs|go|swift|m|mm|css|scss|sass|less|styl|vue|svelte|html?|sql|sh|ps1|proto|xml|lua)$/i.test(rel)) continue;
      // Only the source-set segment is special. A nested package may itself contain src/test.
      const sourceSet = rel.match(/(?:^|\/)src\/([^/]+)\//)?.[1];
      if (/^(?:test|androidTest|testFixtures|testAmap)$/.test(sourceSet)) continue;
      if (!source && /Tests?\.(?:kt|java)$/.test(rel)) continue;
      if (sourceSet !== "main" && /\.(test|spec)\.[mc]?[tj]sx?$/.test(rel)) continue;
      if (rel.startsWith("tools/") && /(?:^|\/)(?:test_[^/]+\.py|[^/]+IT\.kt)$/.test(rel)) continue;
      out.push({ full, rel });
    }
  }
  return out;
}

export function checkSizeRatchet(root, fail) {
  const ratchetPath = path.join(root, "shared/architecture/size-ratchet.json");
  const ratchet = JSON.parse(fs.readFileSync(ratchetPath, "utf8"));
  const defaultMax = ratchet.defaultMaxLines;
  const d6Targets = new Set([
    "RequestToolProjector.java", "TurnRegistry.java", "TurnRetirementSweeper.java",
    "NavigationResolution.java", "NavigationToolPayloadMapper.java", "NavigationProposalAdapter.java",
    "NavigationCandidatePolicy.java", "RuntimePlatformFeed.java", "ReleaseTransitions.java", "ReleaseProjection.java",
    "GatewayTurnCoordinator.java", "McpSkillRegistry.java", "NavigationToolFacade.java",
    "TelemetryV2QueryService.java", "SkillPlatformService.java", "SkillPlatformStore.java",
    "SkillPlatformEvaluation.java", "SkillPlatformReleaseCoordinator.java",
    "ReleaseEvidence.java", "ReleaseQueries.java", "TelemetryV2TurnQueries.java",
    "McpSessionPool.java", "SkillPlatformSyncLoop.java",
  ]);
  const exemptions = ratchet.exemptions || {};
  const seen = new Set();

  const files = walkSourceFiles(root, root);

  for (const { full, rel } of files) {
    const content = fs.readFileSync(full, "utf8");
    if (upstream.has(rel) &&
        createHash("sha256").update(content.replaceAll("\r\n", "\n")).digest("hex") === upstream.get(rel)) continue;
    const lines = physicalLines(content);
    // Keep the named targets protected if moved, and cover new and renamed
    // collaborators by module. The telemetry wave covers queries, not ingestion.
    const splitService = /^AutoVoiceServer\/(skill-manager|skill-mcp|capability-navigation|gateway)\/src\//.test(rel)
      || (rel.startsWith("AutoVoiceServer/telemetry/src/") &&
        !["BatchIngestPipeline.java", "SqliteTelemetryV2Store.java", "TelemetryService.java", "TurnFactReducer.java"]
          .includes(path.basename(rel)));
    const limit = Object.hasOwn(exemptions, rel) ? exemptions[rel] :
      (splitService || d6Targets.has(path.basename(rel))) ? Math.min(600, defaultMax) : defaultMax;
    if (Object.hasOwn(exemptions, rel)) seen.add(rel);
    if (lines > limit) {
      fail(
        "ARCH-GUARD-R01",
        `${rel} has ${lines} lines (limit ${limit}).`,
        "Split responsibilities into smaller cohesive classes instead of growing large files or raising size-ratchet.json.",
      );
    }
  }

  for (const rel of Object.keys(exemptions)) {
    if (!seen.has(rel) && !fs.existsSync(path.join(root, rel))) {
      fail(
        "ARCH-GUARD-R02",
        `Stale exemption in shared/architecture/size-ratchet.json: ${rel} no longer exists.`,
        "Remove the deleted file from shared/architecture/size-ratchet.json.",
      );
    }
  }
}
