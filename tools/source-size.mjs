import fs from "node:fs";
import path from "node:path";

function walkSourceFiles(root, dir, out = []) {
  if (!fs.existsSync(dir)) return out;
  const skipDirs = new Set(["build", "node_modules", ".gradle", ".kotlin", ".idea", "coverage", "__pycache__"]);
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    if (skipDirs.has(entry.name)) continue;
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      walkSourceFiles(root, full, out);
    } else if (entry.isFile()) {
      const rel = path.relative(root, full).replaceAll("\\", "/");
      if (!/\.(kt|java|ts|tsx|py|js|jsx|mjs|cjs|cpp|cc|hpp)$/.test(rel)) continue;
      if (/\/src\/(test|androidTest|testFixtures|testAmap)\//.test(rel)) continue;
      if (!rel.includes("/src/main/") && /(\.test\.|Test\.kt$|Test\.java$|Tests\.kt$|Tests\.java$)/.test(rel)) continue;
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

  const files = ["AutoVoice", "AutoVoiceServer", "shared"]
    .flatMap(dir => walkSourceFiles(root, path.join(root, dir)));

  for (const { full, rel } of files) {
    const content = fs.readFileSync(full, "utf8");
    const lines = content.length === 0 ? 0 : content.split(/\r?\n/).length;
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
