package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.util.*;

/** One release identity and lineage policy for confirmation, observation, retries and recovery. */
record ReleaseTransitions(SkillPlatformStore store, PlatformManifests manifests) {
    static final Set<String> OPEN = Set.of("confirmed", "deploying", "pending", "partial", "unverified", "recovering");

    record Checked(ReleaseView release, RuntimeManifest manifest, RuntimeManifest predecessor,
                   String business, String chat, boolean projected) {}

    /** All paths that advance, serve or supersede a release require the committed projection. */
    Checked pending(long seq, List<String> targets) {
        var checked = inspectPending(seq, targets);
        if (!checked.projected()) throw SkillPlatformRules.conflict("期望清单尚未完成投影，请显式重试");
        return checked;
    }

    /** Partial projections may only be inspected for diagnostics or explicit repair. */
    Checked inspectPending(long seq, List<String> targets) {
        store.legacy().requireTransaction();
        var release = store.release(seq);
        if (release == null || !new ReleaseEvidence(store, manifests).current(seq)
                || !ReleaseEvidence.completeTargets(release) || !OPEN.contains(release.status())
                || release.events().stream().anyMatch(e -> "active".equals(e.type()))
                || !manifests.migrationAllowed()) throw inconsistent();
        var next = manifests.parseManifest(release.manifestJson());
        if (next == null || next.releaseSeq() != seq || !release.releaseId().equals(next.releaseId())
                || !release.contentHash().equals(next.contentHash()) || targets.isEmpty() || new HashSet<>(targets).size() != targets.size()
                || !targets.stream().sorted().toList().equals(release.targets().stream()
                    .map(TargetView::instanceId).sorted().toList())
                || release.targets().stream().anyMatch(t -> t.desiredSeq() != seq
                    || !release.releaseId().equals(t.desiredReleaseId())
                    || !release.contentHash().equals(t.desiredHash()))) throw inconsistent();

        String raw = store.setting("platform_desired_manifest", "");
        var desired = raw.isEmpty() ? manifests.activeManifest() : manifests.parseManifest(raw);
        var active = manifests.activeManifest();
        if (desired == null || active == null || !Long.toString(active.releaseSeq()).equals(store.setting("platform_active_release_seq", ""))
                || active.releaseSeq() < 0 || active.releaseSeq() >= seq
                || (active.releaseSeq() == 0 && !"initial".equals(active.releaseId()))) throw inconsistent();
        if (!active.releaseId().equals(store.setting("platform_active_release_id", ""))) throw inconsistent();
        if (active.releaseSeq() > 0) {
            var baseline = store.release(active.releaseSeq());
            if (baseline == null || !"active".equals(baseline.status()) || !priorManifest(baseline.seq()).equals(active)
                    || !ReleaseEvidence.activationRecorded(baseline) || !ReleaseEvidence.acknowledged(baseline, active)) throw inconsistent();
        }
        String pointer = store.setting("platform_desired_release_seq", "");

        long parent = release.parentSeq() == null ? 0 : release.parentSeq();
        var prior = parent == 0 ? active : priorManifest(parent);
        if (parent != seq - 1 || prior.releaseSeq() != parent || !prior.contentHash().equals(release.baseHash())
                || (!raw.isEmpty() && !desired.equals(next) && !desired.equals(prior))
                || !(pointer.isEmpty() || pointer.equals(Long.toString(parent)) || pointer.equals(Long.toString(seq))))
            throw inconsistent();
        if (release.rollbackTargetSeq() == null) {
            if (!active.equals(prior)) {
                if (!verifiedReplacement(active, prior, release, next)) throw inconsistent();
            } else if (parent > 0 && !"active".equals(store.release(parent).status())) throw inconsistent();
        } else {
            var restored = release.rollbackTargetSeq() == 0 ? manifests.manifestForHash(next.contentHash())
                    : priorManifest(release.rollbackTargetSeq());
            if (restored == null || !active.contentHash().equals(restored.contentHash())
                    || (release.rollbackTargetSeq() > 0 && !active.equals(restored))
                    || active.releaseSeq() != release.rollbackTargetSeq() || release.rollbackTargetSeq() >= parent
                    || !restored.contentHash().equals(next.contentHash())
                    || !store.release(parent).baseHash().equals(next.contentHash())) throw inconsistent();
        }
        var business = manifests.publishedPrompt(next, "business").effective();
        var chat = manifests.publishedPrompt(next, "chat").effective();
        if (!next.validAllHashes(business, chat)) throw inconsistent();
        return new Checked(release, next, prior, business, chat,
                next.equals(desired) && Long.toString(seq).equals(pointer));
    }

    // A build confirmation can be superseded only when it changed nothing except the binary.
    // The active row remains the evaluation baseline. The gateway has already installed its successor.
    boolean revokedBuild(RuntimeManifest active, ReleaseView row, RuntimeManifest build) {
        if (active == null || active.releaseSeq() <= 0 || row == null || row.seq() != active.releaseSeq() + 1
                || !Objects.equals(row.parentSeq(), active.releaseSeq()) || row.rollbackTargetSeq() != null
                || !active.contentHash().equals(row.baseHash()) || row.confirmedAt() == null || row.activatedAt() != null
                || !row.contentHash().equals(row.candidateHash()) || !ReleaseEvidence.completeTargets(row)
                || row.events().stream().anyMatch(e -> Set.of("active", "confirmed", "recovery_requested").contains(e.type()))
                || active.buildSha().equals(build.buildSha()) || !build.buildSha().matches("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}")
                || "recovering".equals(row.status())
                || !new PublishedConnections(store).revoked(active)) return false;
        var events = row.events().stream().filter(e -> "build_confirmed".equals(e.type())).toList();
        if (events.size() != 1) return false;
        var event = events.getFirst().data();
        var original = store.release(active.releaseSeq());
        var business = manifests.publishedPrompt(active, "business").effective();
        var chat = manifests.publishedPrompt(active, "chat").effective();
        return original != null && active.buildSha().equals(event.path("oldBuild").textValue())
                && row.releaseId().equals("build-" + row.seq() + "-" + build.buildSha().substring(0, 8))
                && build.buildSha().equals(event.path("newBuild").textValue())
                && original.targets().stream().map(TargetView::instanceId).sorted().toList().equals(
                        row.targets().stream().map(TargetView::instanceId).sorted().toList())
                && active.validAllHashes(business, chat)
                && build.equals(ReleaseBuildEvidence.onBuild(active, build.buildSha(), business, chat)
                        .withRelease(row.seq(), row.releaseId()));
    }

    private boolean verifiedReplacement(RuntimeManifest active, RuntimeManifest prior, ReleaseView row, RuntimeManifest next) {
        var parent = store.release(prior.releaseSeq());
        if (parent == null || !"superseded".equals(parent.status()) || !revokedBuild(active, parent, prior))
            return false;
        // The published projection must remain verifiable even after candidate archival.
        com.fasterxml.jackson.databind.JsonNode dependency;
        try {
            var meta = JSON.readTree(store.setting("platform_release_meta_" + row.seq(), ""));
            dependency = meta.path("replacementDependency");
            var digest = hash(dependency);
            if (!digest.equals(meta.path("dependencyHash").textValue())
                    || !active.contentHash().equals(meta.path("baselineHash").textValue())
                    || !active.contentHash().equals(dependency.path("baseHash").textValue())
                    || !next.contentHash().equals(dependency.path("candidateHash").textValue())
                    || !prior.buildSha().equals(dependency.path("recoveryBuild").textValue())
                    || !row.candidateHash().equals(meta.path("candidateHash").textValue())
                    || !row.candidateHash().equals(hash(Map.of("manifest", next.contentHash(), "dependency", digest))))
                return false;
        } catch (java.io.IOException | RuntimeException malformed) { return false; }
        return dependency.path("recoveryParentSeq").asLong(-1) == parent.seq()
                && parent.contentHash().equals(dependency.path("recoveryParentHash").textValue())
                && parent.releaseId().equals(dependency.path("recoveryParentId").textValue())
                && parent.events().stream().anyMatch(e -> "superseded".equals(e.type())
                        && row.releaseId().equals(e.data().path("releaseId").textValue()))
                && row.events().stream().anyMatch(e -> "credential_recovery".equals(e.type())
                        && active.contentHash().equals(e.data().path("originalHash").textValue())
                        && active.releaseSeq() == e.data().path("baseSeq").asLong(-1)
                        && parent.contentHash().equals(e.data().path("parentHash").textValue())
                        && parent.seq() == e.data().path("parentSeq").asLong(-1));
    }

    /** Never reconstruct active state from a detached row or an unacknowledged target. */
    RuntimeManifest activation(ReleaseView release) {
        store.legacy().requireTransaction();
        var current = store.release(release.seq());
        if (current == null || !new ReleaseEvidence(store, manifests).current(current.seq())
                || !current.releaseId().equals(release.releaseId()) || current.targets().isEmpty())
            throw inconsistent();
        if (!"active".equals(current.status())) {
            var ids = current.targets().stream().map(TargetView::instanceId).toList();
            var checked = pending(current.seq(), ids);
            if (!ReleaseEvidence.acknowledged(current, checked.manifest())) throw inconsistent();
            return checked.manifest();
        }
        // Historical activation is authoritative when repairing legacy partial projections.
        var manifest = priorManifest(current.seq());
        long parent = current.parentSeq() == null ? 0 : current.parentSeq();
        if (parent != current.seq() - 1) throw inconsistent();
        var base = parent == 0 ? manifests.parseManifest(store.setting("platform_manifest_by_hash_" + current.baseHash(), ""))
                : priorManifest(parent);
        if (base == null || !base.contentHash().equals(current.baseHash())
                || !ReleaseEvidence.activationRecorded(current) || !ReleaseEvidence.acknowledged(current, manifest)
                || !manifest.validAllHashes(manifests.publishedPrompt(manifest, "business").effective(),
                        manifests.publishedPrompt(manifest, "chat").effective())) throw inconsistent();
        // Hash-indexed artifacts may have been reissued with another release identity.
        if (parent == 0) base = base.withRelease(0, "initial");
        new ReleaseEvidence(store, manifests).requireRepairable(current, manifest, base);
        return manifest;
    }

    private RuntimeManifest priorManifest(long seq) {
        var row = store.release(seq);
        var manifest = row == null ? null : manifests.parseManifest(row.manifestJson());
        if (manifest == null || manifest.releaseSeq() != seq || !manifest.releaseId().equals(row.releaseId())
                || !manifest.contentHash().equals(row.contentHash())) throw inconsistent();
        return manifest;
    }

    private static RuntimeException inconsistent() {
        return SkillPlatformRules.conflict("发布清单、目标实例或基线不一致，请人工核对后再重试");
    }

    static boolean matches(RuntimeManifest manifest, RuntimeManifestClient.Receipt receipt) {
        return manifest != null && receipt != null && manifest.releaseSeq() == receipt.releaseSeq()
                && manifest.releaseId().equals(receipt.releaseId())
                && manifest.contentHash().equals(receipt.contentHash())
                && manifest.buildSha().equals(receipt.buildSha());
    }

    static boolean canRecover(String state, boolean hasMismatchOrAck) {
        return switch (state) {
            case "partial", "unverified" -> true;
            case "confirmed", "deploying", "pending" -> hasMismatchOrAck;
            default -> false;
        };
    }

    /** Compare one observation with the checked manifest. Only a full identity match can write an ACK. */
    static TargetView observe(String target, RuntimeManifest desired, RuntimeManifestClient.Receipt receipt, long now) {
        long seq = desired.releaseSeq();
        String state;
        String reason;
        if (receipt == null) {
            state = "unverified";
            reason = "missing_instance";
        } else if (!target.equals(receipt.instanceId())) {
            throw inconsistent();
        } else if (receipt.state() == null || "unverified".equals(receipt.state()) || "unreachable".equals(receipt.state())) {
            state = "unverified";
            reason = reasonOr(receipt, "unreachable");
            if (receipt.releaseSeq() <= 0) now = 0;
        } else if (receipt.releaseSeq() > seq) {
            state = "mismatch";
            reason = "future_release_version";
        } else if (receipt.releaseSeq() < seq) {
            state = "pending";
            reason = "stale_release_seq";
        } else if (!desired.releaseId().equals(receipt.releaseId())) {
            state = "mismatch";
            reason = "release_id_mismatch";
        } else if (!desired.contentHash().equals(receipt.contentHash())) {
            state = "mismatch";
            reason = "hash_mismatch";
        } else if (!matches(desired, receipt)) {
            state = "unverified";
            reason = "build_mismatch";
        } else if (!"active".equals(receipt.state()) && !"observed".equals(receipt.state())) {
            state = "pending";
            reason = reasonOr(receipt, "not_active");
        } else {
            state = "active";
            reason = "";
        }
        boolean ack = state.equals("active");
        return new TargetView(target, desired.contentHash(), seq, desired.releaseId(), state,
                receipt == null ? "" : Objects.toString(receipt.contentHash(), ""), receipt == null ? 0 : receipt.releaseSeq(),
                receipt == null ? "" : Objects.toString(receipt.buildSha(), ""), reason, now,
                ack ? seq : 0, ack ? desired.contentHash() : "");
    }

    private static String reasonOr(RuntimeManifestClient.Receipt receipt, String fallback) {
        return receipt.reason() == null || receipt.reason().isBlank() ? fallback : receipt.reason();
    }

    /** A live observation never overwrites historical activation evidence. */
    static LiveHealth health(ReleaseView release, RuntimeManifest desired, List<String> members,
                             RuntimeManifestClient.Status status, long now) {
        var fixed = release.targets().stream().map(TargetView::instanceId).sorted().toList();
        if (fixed.isEmpty()) return new LiveHealth("unverified", List.of(), List.of("membership_changed"));
        var anomalies = new ArrayList<String>();
        if (!fixed.equals(members.stream().sorted().toList())) anomalies.add("membership_changed");
        var byId = new HashMap<String, RuntimeManifestClient.Receipt>();
        var seen = new HashSet<String>();
        if (status != null && status.instances() != null) {
            for (var receipt : status.instances()) {
                String id = receipt.instanceId();
                if (!fixed.contains(id)) anomalies.add("unexpected_instance:" + id);
                if (seen.add(id)) byId.put(id, receipt);
                else {
                    byId.remove(id);
                    anomalies.add("duplicate_instance:" + id);
                }
            }
        }
        var observations = fixed.stream().map(id -> observe(id, desired, byId.get(id), now)).toList();
        int active = (int) observations.stream().filter(t -> "active".equals(t.state())).count();
        boolean unknown = observations.stream().allMatch(t -> "unverified".equals(t.state()));
        boolean mismatch = observations.stream().anyMatch(t -> "mismatch".equals(t.state()));
        if (active == fixed.size() && status != null && !"active".equals(status.state()))
            anomalies.add("runtime_status:" + status.state());
        Collections.sort(anomalies);
        return new LiveHealth(next("pending", fixed.size(), active, unknown, mismatch || !anomalies.isEmpty()),
                observations, List.copyOf(anomalies));
    }

    static String next(String current, int count, int active, boolean allUnverified, boolean mismatch) {
        if ("active".equals(current)) return current;
        if (!OPEN.contains(current) || count < 1 || active < 0 || active > count) throw inconsistent();
        if (active == count && !mismatch) return "active";
        if ("recovering".equals(current)) return current;
        if (active > 0 || mismatch) return "partial";
        return allUnverified ? "unverified" : "pending";
    }

    void requireRecoverable(Checked checked, List<RuntimeManifestClient.Receipt> receipts) {
        var connections = new PublishedConnections(store);
        var degraded = connections.revoked(checked.manifest())
                ? connections.withoutRevoked(checked.manifest(), checked.business(), checked.chat()) : null;
        var release = checked.release();
        var targets = release.targets().stream().map(TargetView::instanceId).sorted().toList();
        if (!targets.equals(receipts.stream().map(RuntimeManifestClient.Receipt::instanceId).sorted().toList()))
            throw inconsistent();
        for (var receipt : receipts) {
            if (receipt.state() == null || !Set.of("active", "observed", "pending", "mismatch").contains(receipt.state())
                    || (!matches(checked.predecessor(), receipt) && !matches(checked.manifest(), receipt)
                        && !("pending".equals(receipt.state()) && "credential_revoked".equals(receipt.reason())
                            && matches(degraded, receipt))))
                throw SkillPlatformRules.conflict("实例版本、发布 ID 或构建无法核实，停止自动恢复");
        }
    }
}
