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
        var commands = new ReleaseCommandEvidence(store, manifests);
        if (!commands.valid(release, next) || targets.isEmpty() || new HashSet<>(targets).size() != targets.size()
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
                    || !commands.valid(baseline, active) || !ReleaseEvidence.activationRecorded(baseline)
                    || !ReleaseEvidence.acknowledged(baseline, active) || !historicalReplacement(baseline, active))
                throw inconsistent();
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

    // Callers must inspect the entire chain first. Only a fully installed, revoked
    // release may be superseded, and only if restoring the active baseline is unsafe.
    boolean replaceable(RuntimeManifest active, ReleaseView row, RuntimeManifest desired) {
        if (active == null || active.releaseSeq() <= 0 || row.seq() <= active.releaseSeq()
                || row.rollbackTargetSeq() != null || row.activatedAt() != null || row.confirmedAt() == null
                || row.events().stream().anyMatch(e -> "active".equals(e.type()))
                || !desired.buildSha().matches("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}")) return false;
        var original = store.release(active.releaseSeq());
        return original != null && members(original).equals(members(row))
                && active.validAllHashes(manifests.publishedPrompt(active, "business").effective(),
                        manifests.publishedPrompt(active, "chat").effective())
                && new PublishedConnections(store).revokedBoth(active, desired)
                && desired.validAllHashes(manifests.publishedPrompt(desired, "business").effective(),
                        manifests.publishedPrompt(desired, "chat").effective());
    }

    private static List<String> members(ReleaseView row) {
        return row.targets().stream().map(TargetView::instanceId).sorted().toList();
    }

    // Iterative and strictly descending, independent of the history page size or candidate retention.
    private boolean verifiedReplacement(RuntimeManifest active, RuntimeManifest prior, ReleaseView row, RuntimeManifest next) {
        var commands = new ReleaseCommandEvidence(store, manifests);
        while (prior.releaseSeq() > active.releaseSeq()) {
            var parent = store.release(prior.releaseSeq());
            if (parent == null || !"superseded".equals(parent.status()) || !commands.valid(parent, prior)
                    || !replaceable(active, parent, prior) || row.seq() != parent.seq() + 1
                    || !members(parent).equals(members(row)) || !parent.contentHash().equals(row.baseHash())
                    || !verifiedLink(active, prior, parent, row, next)) return false;
            row = parent;
            next = prior;
            prior = priorManifest(row.seq() - 1);
        }
        return prior.equals(active) && active.contentHash().equals(row.baseHash());
    }

    private boolean verifiedLink(RuntimeManifest active, RuntimeManifest prior, ReleaseView parent,
                                 ReleaseView row, RuntimeManifest next) {
        var superseded = ReleaseCommandEvidence.events(parent, "superseded");
        var recovery = ReleaseCommandEvidence.events(row, "credential_recovery");
        var confirmed = ReleaseCommandEvidence.events(row, "confirmed");
        if (superseded.size() != 1 || recovery.size() != 1 || confirmed.size() != 1) return false;
        var child = superseded.getFirst().data();
        var event = recovery.getFirst().data();
        try {
            var meta = JSON.readTree(store.setting("platform_release_meta_" + row.seq(), ""));
            var dependency = meta.path("replacementDependency");
            var watermarks = dependency.path("revocations");
            if (!watermarks.isObject() || !watermarks.equals(event.path("revocations"))) return false;
            var frozen = new TreeMap<String, Long>();
            for (var it = watermarks.fields(); it.hasNext();) {
                var entry = it.next();
                var mark = entry.getValue();
                if (!mark.isIntegralNumber() || !mark.canConvertToLong() || mark.longValue() < 0) return false;
                frozen.put(entry.getKey(), mark.longValue());
            }
            if (!new PublishedConnections(store).covers(frozen)
                    || !PublishedConnections.revoked(active, frozen) || !PublishedConnections.revoked(prior, frozen)
                    || PublishedConnections.revoked(next, frozen)) return false;
            // Previously issued build-only replacements predate the explicit cohort fields.
            if (dependency.has("recoveryBaseSeq")) {
                if (!ReleaseCommandEvidence.number(dependency, "recoveryBaseSeq", active.releaseSeq())
                        || !active.releaseId().equals(dependency.path("recoveryBaseId").textValue())
                        || !dependency.path("recoveryTargets").equals(JSON.valueToTree(members(row)))) return false;
            } else if (!parent.releaseId().startsWith("build-")) return false;
            return hash(dependency).equals(meta.path("dependencyHash").textValue())
                    && active.contentHash().equals(meta.path("baselineHash").textValue())
                    && active.contentHash().equals(dependency.path("baseHash").textValue())
                    && next.contentHash().equals(dependency.path("candidateHash").textValue())
                    && prior.buildSha().equals(next.buildSha())
                    && prior.buildSha().equals(dependency.path("recoveryBuild").textValue())
                    && ReleaseCommandEvidence.number(dependency, "recoveryParentSeq", parent.seq())
                    && parent.contentHash().equals(dependency.path("recoveryParentHash").textValue())
                    && parent.releaseId().equals(dependency.path("recoveryParentId").textValue())
                    && row.releaseId().equals(child.path("releaseId").textValue())
                    && row.candidateHash().equals(child.path("candidateHash").textValue())
                    && ReleaseCommandEvidence.number(child, "releaseSeq", row.seq())
                    && active.contentHash().equals(event.path("originalHash").textValue())
                    && active.buildSha().equals(event.path("oldBuild").textValue())
                    && prior.buildSha().equals(event.path("newBuild").textValue())
                    && confirmed.getFirst().data().path("taskId").equals(event.path("taskId"))
                    && event.path("targets").equals(JSON.valueToTree(members(row)))
                    && ReleaseCommandEvidence.number(event, "baseSeq", active.releaseSeq())
                    && parent.contentHash().equals(event.path("parentHash").textValue())
                    && ReleaseCommandEvidence.number(event, "parentSeq", parent.seq());
        } catch (java.io.IOException | RuntimeException malformed) { return false; }
    }

    // A retry must not convert a damaged replacement chain into a new source of truth.
    private boolean historicalReplacement(ReleaseView row, RuntimeManifest next) {
        if (row.seq() <= 1 || row.rollbackTargetSeq() != null) return true;
        var parent = store.release(row.seq() - 1);
        if (parent == null) return false;
        var events = ReleaseCommandEvidence.events(row, "credential_recovery");
        if ("active".equals(parent.status()))
            return events.isEmpty() || events.size() == 1
                    && ReleaseCommandEvidence.number(events.getFirst().data(), "baseSeq", parent.seq());
        if (!"superseded".equals(parent.status()) || events.size() != 1) return false;
        long seq = events.getFirst().data().path("baseSeq").asLong(-1);
        if (seq <= 0 || seq >= parent.seq()) return false;
        var active = priorManifest(seq);
        var baseline = store.release(seq);
        return "active".equals(baseline.status()) && new ReleaseCommandEvidence(store, manifests).valid(baseline, active)
                && ReleaseEvidence.activationRecorded(baseline) && ReleaseEvidence.acknowledged(baseline, active)
                && verifiedReplacement(active, priorManifest(parent.seq()), row, next);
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
        if (!new ReleaseCommandEvidence(store, manifests).valid(current, manifest)
                || !historicalReplacement(current, manifest)) throw inconsistent();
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
