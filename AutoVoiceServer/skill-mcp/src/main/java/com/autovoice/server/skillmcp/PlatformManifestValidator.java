package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.skill.DeviceActionCatalog;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.contracts.skill.SkillRouter;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Pure validation rules for skill platform release transitions and tool/grant consistency. */
final class PlatformManifestValidator {
    private PlatformManifestValidator() {}

    static void validateReleaseIdentity(PlatformConfig next) {
        if (next.releaseSeq() < 0 || next.releaseId().isBlank() || !next.contentHash().matches("[a-f0-9]{64}")
                || (next.releaseSeq() <= 1 && !next.parentReleaseId().isEmpty())
                || next.releaseId().equals(next.parentReleaseId()))
            throw new IllegalArgumentException("invalid release identity");
    }

    static void validateReleaseTransition(PlatformConfig previous, PlatformConfig next) {
        if (previous.managed() && !next.managed())
            throw new IllegalArgumentException("managed release unavailable; keeping previous snapshot");
        if (!next.managed()) return;
        validateReleaseIdentity(next);
        if (previous.managed() && next.releaseSeq() > 1 && next.parentReleaseId().isBlank())
            throw new IllegalArgumentException("missing release parent");
        if (!previous.managed()) return;
        if (next.releaseSeq() < previous.releaseSeq())
            throw new IllegalArgumentException("stale release sequence " + next.releaseSeq());
        if (next.releaseSeq() == previous.releaseSeq()) {
            previous.connectionFingerprints().forEach((id, fingerprint) -> {
                if (!next.revoked(id, previous.sourceRevisions().getOrDefault(id, Long.MAX_VALUE))
                        && !fingerprint.equals(next.connectionFingerprints().get(id)))
                    throw new IllegalArgumentException("conflicting connection fingerprint");
            });
            if (previous.sameInitialProjection(next)) return;
            if (!next.releaseId().equals(previous.releaseId()) || !next.contentHash().equals(previous.contentHash())
                    || !next.parentReleaseId().equals(previous.parentReleaseId())
                    || !next.acceptedFromHashes().equals(previous.acceptedFromHashes()) || !previous.samePayload(next))
                throw new IllegalArgumentException("conflicting content for release sequence " + next.releaseSeq());
            return;
        }
        // First publication has no release row for its initial baseline. A recovering gateway
        // can skip the failed parent, but must still be on a hash explicitly admitted by the feed.
        boolean adjacent = next.releaseSeq() - previous.releaseSeq() == 1;
        if (next.releaseId().equals(previous.releaseId())
                || (adjacent && previous.releaseSeq() > 0 && !next.parentReleaseId().equals(previous.releaseId()))
                || (!adjacent && next.parentReleaseId().equals(previous.releaseId()))
                || !next.acceptedFromHashes().contains(previous.contentHash())
                || (previous.contentHash().equals(next.contentHash()) && !previous.samePayload(next)))
            throw new IllegalArgumentException("release precondition mismatch");
    }

    /** Check the entire enabled response before passing any endpoint or credential to a factory. */
    static void validateConnections(PlatformConfig feed, List<SkillConfig> configs, boolean http,
                                    CredentialRevocations revocations) {
        if (!feed.managed()) return;
        var expected = new LinkedHashMap<String, RuntimeManifest.Source>();
        for (var group : List.of(feed.sources(), feed.chatSources())) {
            for (var source : group) {
                if (DeviceActionCatalog.isVehicleSource(source.id()) || !source.connected()) continue;
                if (DeviceActionCatalog.KIND.equals(source.effectiveKind()) || source.revision() <= 0
                        || !(group == feed.sources() ? "llm" : "chat").equals(source.scope())
                        || !Objects.equals(feed.sourceRevisions().getOrDefault(source.id(), source.revision()), source.revision())
                        || expected.put(source.id(), source) != null)
                    throw new IllegalArgumentException("invalid source identity");
            }
        }
        expected.values().removeIf(s -> feed.revoked(s.id(), s.revision()));
        if ((http || !feed.connectionFingerprints().isEmpty())
                && !expected.keySet().equals(feed.connectionFingerprints().keySet()))
            throw new IllegalArgumentException("incomplete connection projection");
        for (var cfg : configs) {
            var source = expected.remove(cfg.id());
            if (source == null || !cfg.enabled() || !source.scope().equals(cfg.scope())
                    || source.revision() != cfg.updatedAt() || !Objects.equals(source.declarations(), cfg.capabilities())
                    || ((http || cfg.releaseId() != null) && !feed.releaseId().equals(cfg.releaseId()))
                    || (!feed.connectionFingerprints().isEmpty()
                        && !cfg.fingerprint(feed.releaseId()).equals(feed.connectionFingerprints().get(cfg.id())))
                    || revocations.blocks(cfg))
                throw new IllegalArgumentException("connection does not match release: " + cfg.id());
        }
        if (!expected.isEmpty()) throw new IllegalArgumentException("missing declared connection");
    }

    static void validatePlatformConfig(PlatformConfig platform, Map<String, McpToolSession> sessions,
                                       Set<String> drifted) {
        if (!platform.managed()) return;
        Map<String, RuntimeManifest.Skill> skills = new LinkedHashMap<>();
        for (var skill : platform.skills()) {
            if (!SkillRouter.isSupportedRange(skill.range()))
                throw new IllegalArgumentException("unsupported skill range " + skill.range());
            if (skills.put(skill.id(), skill) != null)
                throw new IllegalArgumentException("duplicate skill " + skill.id());
            Set<String> names = new LinkedHashSet<>();
            for (var binding : skill.bindings()) {
                if (DeviceActionCatalog.isVehicleSource(binding.sourceId())
                        && !DeviceActionCatalog.allowsVehicleBinding(skill.range(), binding.toolName(), binding.toolRevision()))
                    throw new IllegalArgumentException("unauthorized vehicle binding " + skill.id());
                if (!names.add(binding.toolName()))
                    throw new IllegalArgumentException("duplicate skill tool " + binding.toolName());
            }
        }
        Set<String> ranges = new LinkedHashSet<>();
        for (var route : platform.routes()) {
            if (!SkillRouter.isSupportedRange(route.range()))
                throw new IllegalArgumentException("unsupported route range " + route.range());
            if (!ranges.add(route.range()))
                throw new IllegalArgumentException("duplicate route range " + route.range());
            var skill = skills.get(route.skillId());
            if (skill == null || skill.revision() != route.skillRevision() || !skill.range().equals(route.range()))
                throw new IllegalArgumentException("route does not match skill revision " + route.range());
        }
        Map<String, RuntimeManifest.Source> declared = new LinkedHashMap<>();
        for (var group : List.of(platform.sources(), platform.chatSources())) {
            for (var source : group) {
                String key = source.scope() + "\u0000" + source.id();
                if (declared.put(key, source) != null)
                    throw new IllegalArgumentException("duplicate declared source " + source.id());
                Long expectedRevision = platform.sourceRevisions().get(source.id());
                if (expectedRevision != null && expectedRevision != source.revision())
                    throw new IllegalArgumentException("source revision mismatch " + source.id());
                if (DeviceActionCatalog.isVehicleSource(source.id()) || DeviceActionCatalog.KIND.equals(source.effectiveKind())) {
                    if (!DeviceActionCatalog.vehicleSource().equals(source) || platform.chatSources().contains(source))
                        throw new IllegalArgumentException("unverified vehicle source " + source.id());
                    continue;
                }
                if (!source.connected() || platform.revoked(source.id(), source.revision())) continue;
                var session = sessions.get(source.id());
                if (session == null)
                    throw new IllegalArgumentException("declared source unavailable: " + source.id());
                for (var declaredTool : source.tools()) {
                    String toolKey = source.id() + "/" + declaredTool.name();
                    var ref = source.tools().stream().filter(t -> t.name().equals(declaredTool.name())).findFirst();
                    if (ref.isEmpty()) continue;
                    // Catalog drift: verified tools must keep exact description and schema.
                    var discovered = session.tools().get(declaredTool.name());
                    if (!declaredTool.equals(discovered)) {
                        drifted.add(toolKey);
                    }
                }
            }
        }
        Map<String, RuntimeManifest.SkillGrant> grants = new LinkedHashMap<>();
        for (var grant : platform.grants()) {
            if (grants.put(grant.skillId(), grant) != null)
                throw new IllegalArgumentException("duplicate grant " + grant.skillId());
        }
        for (var skill : platform.skills()) {
            var grant = grants.get(skill.id());
            List<RuntimeManifest.SkillTool> allowed = grant == null ? List.of() : grant.tools();
            if (grant == null && !skill.bindings().isEmpty())
                throw new IllegalArgumentException("missing grant " + skill.id());
            if (grant != null && !grant.range().equals(skill.range()))
                throw new IllegalArgumentException("grant range mismatch " + skill.id());
            if (!allowed.isEmpty() && !skill.bindings().containsAll(allowed))
                throw new IllegalArgumentException("grant exceeds skill binding " + skill.id());
            for (var ref : allowed) {
                if (!skill.bindings().contains(ref))
                    throw new IllegalArgumentException("unbound grant tool " + ref.key());
                String declaredKey = skill.scope() + "\u0000" + ref.sourceId();
                var source = declared.get(declaredKey);
                if (source == null || !source.connected())
                    throw new IllegalArgumentException("unverified source " + ref.sourceId());
                var declaredTool = source.tools().stream().filter(t -> t.name().equals(ref.toolName())).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("undeclared tool " + ref.key()));
                Long expectedRevision = platform.toolRevisions().get(ref.key());
                if (expectedRevision != null && expectedRevision != ref.toolRevision())
                    throw new IllegalArgumentException("tool revision mismatch " + ref.key());
                Long sourceRevision = platform.sourceRevisions().get(ref.sourceId());
                if (sourceRevision != null && sourceRevision != source.revision())
                    throw new IllegalArgumentException("source revision mismatch " + ref.sourceId());
                if (DeviceActionCatalog.KIND.equals(source.effectiveKind())) {
                    if (!DeviceActionCatalog.matches(ref.sourceId(), declaredTool)) {
                        drifted.add(ref.key());
                    }
                    continue;
                }
                if (platform.revoked(source.id(), source.revision())) continue;
                var session = sessions.get(ref.sourceId());
                if (session == null)
                    throw new IllegalArgumentException("granted source unavailable: " + ref.sourceId());
                var discovered = session.tools().get(ref.toolName());
                if (!declaredTool.equals(discovered)) drifted.add(ref.key());
            }
        }
    }
}
