package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.util.*;

/** An ACK and a membership snapshot cannot substitute for the original publication command. */
record ReleaseCommandEvidence(SkillPlatformStore store, PlatformManifests manifests) {
    private static final Set<String> COMMANDS = Set.of("confirmed", "build_confirmed", "recovery_requested");

    boolean valid(ReleaseView row, RuntimeManifest manifest) {
        if (!ReleaseEvidence.completeTargets(row) || manifest == null || manifest.releaseSeq() != row.seq()
                || !manifest.releaseId().equals(row.releaseId()) || !manifest.contentHash().equals(row.contentHash())
                || (row.parentSeq() == null ? 0 : row.parentSeq()) != row.seq() - 1) return false;
        var imported = events(row, "import_confirmed_v1");
        var commands = row.events().stream().filter(e -> COMMANDS.contains(e.type())).toList();
        if (!imported.isEmpty()) {
            // Only a versioned, independently reviewed import of a pre-command release.
            // Never synthesize this evidence on startup or retry.
            var proof = imported.getFirst().data();
            return imported.size() == 1 && row.rollbackTargetSeq() == null && row.confirmedAt() == null
                    && !row.releaseId().matches("(rel|build|recover)-.*")
                    && row.contentHash().equals(row.candidateHash())
                    && row.releaseId().equals(proof.path("releaseId").textValue())
                    && row.contentHash().equals(proof.path("contentHash").textValue())
                    && row.baseHash().equals(proof.path("baseHash").textValue())
                    && commands.size() <= 1 && commands.stream().allMatch(e -> e.data().size() == 1);
        }
        if (commands.size() != 1 || events(row, "targets_bound").size() != 1 || row.parentSeq() == null)
            return false;
        var command = commands.getFirst();
        var data = command.data();
        if (!row.actor().equals(command.actor()) || !row.reason().equals(command.reason())
                || !row.sessionId().equals(command.sessionId())) return false;
        if (row.rollbackTargetSeq() != null) {
            long target = row.rollbackTargetSeq();
            return "recovery_requested".equals(command.type()) && row.confirmedAt() == null
                    && row.contentHash().equals(row.candidateHash())
                    && row.releaseId().equals("recover-" + row.parentSeq() + "-" + row.contentHash().substring(0, 8) + "-" + row.seq())
                    && target == row.parentSeq() - 1 && target >= 0
                    && number(data, "failedReleaseSeq", row.parentSeq()) && number(data, "predecessorSeq", target)
                    && row.baseHash().equals(data.path("beforeHash").textValue())
                    && row.contentHash().equals(data.path("afterHash").textValue());
        }
        if (row.confirmedAt() == null || row.confirmedAt() <= 0 || "recovering".equals(row.status())) return false;
        if ("build_confirmed".equals(command.type())) {
            var parent = store.release(row.parentSeq());
            var base = parent == null ? null : manifests.parseManifest(parent.manifestJson());
            String build = manifest.buildSha();
            if (base == null || !row.baseHash().equals(base.contentHash()) || build.equals(base.buildSha())
                    || !build.matches("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}")) return false;
            return row.contentHash().equals(row.candidateHash())
                    && row.releaseId().equals("build-" + row.seq() + "-" + build.substring(0, 8))
                    && base.buildSha().equals(data.path("oldBuild").textValue())
                    && build.equals(data.path("newBuild").textValue())
                    && manifest.equals(ReleaseBuildEvidence.onBuild(base, build,
                            manifests.publishedPrompt(base, "business").effective(),
                            manifests.publishedPrompt(base, "chat").effective()).withRelease(row.seq(), row.releaseId()));
        }
        if (!"confirmed".equals(command.type()) || !row.candidateHash().matches("[0-9a-f]{64}")
                || !row.candidateHash().equals(data.path("candidateHash").textValue())
                || !row.contentHash().equals(data.path("afterHash").textValue())
                || !data.path("reportSetHash").asText("").matches("[0-9a-f]{64}")
                || !data.path("taskId").isTextual() || data.path("taskId").textValue().isBlank()) return false;
        try {
            var meta = JSON.readTree(store.setting("platform_release_meta_" + row.seq(), ""));
            // Older evaluated commands predate the independent report-set snapshot.
            String id = "rel-" + row.seq() + "-" + row.candidateHash().substring(0, 8);
            if (!row.releaseId().equals(meta.has("confirmationV1") ? id + "-v2" : id)) return false;
            if (meta.has("confirmationV1")) {
                var snapshot = meta.path("confirmationV1");
                var parent = store.release(row.parentSeq());
                var parentId = row.parentSeq() == 0 ? "initial" : parent == null ? null : parent.releaseId();
                var recovery = events(row, "credential_recovery");
                if (parentId == null || !parentId.equals(snapshot.path("parentId").textValue())
                        || !number(snapshot, "parentSeq", row.parentSeq())
                        || !number(snapshot, "confirmedAt", row.confirmedAt())
                        || !data.equals(snapshot.path("data")) || !snapshot.path("replacing").isBoolean()
                        || recovery.size() != (snapshot.path("replacing").booleanValue() ? 1 : 0)) return false;
                if (recovery.isEmpty()) {
                    if (!number(snapshot, "baseSeq", row.parentSeq())) return false;
                } else {
                    var event = recovery.getFirst().data();
                    if (!snapshot.path("baseSeq").equals(event.path("baseSeq"))
                            || !number(event, "parentSeq", row.parentSeq())
                            || !row.baseHash().equals(event.path("parentHash").textValue())
                            || !manifest.buildSha().equals(event.path("newBuild").textValue())
                            || !data.path("baselineHash").equals(event.path("originalHash"))
                            || !data.path("taskId").equals(event.path("taskId"))
                            || !data.path("targets").equals(event.path("targets"))) return false;
                }
            }
            var dep = meta.path("dependencyHash").textValue();
            var baseline = meta.path("baselineHash").textValue();
            return dep != null && baseline != null && baseline.equals(data.path("baselineHash").textValue())
                    && (meta.has("replacementDependency") || baseline.equals(row.baseHash()))
                    && row.candidateHash().equals(meta.path("candidateHash").textValue())
                    && row.candidateHash().equals(hash(Map.of("manifest", row.contentHash(), "dependency", dep)));
        } catch (java.io.IOException | RuntimeException malformed) { return false; }
    }

    static List<EventView> events(ReleaseView row, String type) {
        return row.events().stream().filter(e -> type.equals(e.type())).toList();
    }

    static boolean number(com.fasterxml.jackson.databind.JsonNode data, String key, long value) {
        var node = data.path(key);
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() == value;
    }
}
