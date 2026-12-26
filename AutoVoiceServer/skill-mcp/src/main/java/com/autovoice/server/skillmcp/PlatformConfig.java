package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.util.*;

/**
 * Active release projection consumed by gateway and isolated evaluation workers.
 * Credentials never appear here; connections arrive through the existing service-token view.
 */
public record PlatformConfig(String releaseId, long releaseSeq, String contentHash, String parentReleaseId,
                             List<String> acceptedFromHashes, String businessPrompt, String chatPrompt,
                             List<RuntimeManifest.Source> sources, List<RuntimeManifest.Source> chatSources,
                             List<RuntimeManifest.Skill> skills, List<RuntimeManifest.SkillRoute> routes,
                             List<RuntimeManifest.SkillGrant> grants,
                             List<String> revokedConnections, Map<String,Long> toolRevisions,
                             Map<String,Long> sourceRevisions, Map<String, Long> revokedThrough,
                             Map<String, String> connectionFingerprints,
                             boolean frozenConnections) {
    public PlatformConfig(String releaseId, long releaseSeq, String contentHash, String parentReleaseId,
                          List<String> acceptedFromHashes, String businessPrompt, String chatPrompt,
                          List<RuntimeManifest.Source> sources, List<RuntimeManifest.Source> chatSources,
                          List<RuntimeManifest.Skill> skills, List<RuntimeManifest.SkillRoute> routes,
                          List<RuntimeManifest.SkillGrant> grants,
                          List<String> revokedConnections, Map<String,Long> toolRevisions,
                          Map<String,Long> sourceRevisions, Map<String, Long> revokedThrough,
                          Map<String, String> connectionFingerprints) {
        this(releaseId, releaseSeq, contentHash, parentReleaseId, acceptedFromHashes, businessPrompt, chatPrompt,
                sources, chatSources, skills, routes, grants, revokedConnections, toolRevisions, sourceRevisions,
                revokedThrough, connectionFingerprints, false);
    }

    public PlatformConfig(String releaseId, long releaseSeq, String contentHash, String parentReleaseId,
                             List<String> acceptedFromHashes, String businessPrompt, String chatPrompt,
                             List<RuntimeManifest.Source> sources, List<RuntimeManifest.Source> chatSources,
                             List<RuntimeManifest.Skill> skills, List<RuntimeManifest.SkillRoute> routes,
                             List<RuntimeManifest.SkillGrant> grants,
                             List<String> revokedConnections, Map<String,Long> toolRevisions,
                             Map<String,Long> sourceRevisions) {
        this(releaseId, releaseSeq, contentHash, parentReleaseId, acceptedFromHashes, businessPrompt, chatPrompt,
                sources, chatSources, skills, routes, grants, revokedConnections, toolRevisions, sourceRevisions,
                Map.of(), Map.of());
    }

    public PlatformConfig {
        releaseId = releaseId == null ? "" : releaseId;
        contentHash = contentHash == null ? "" : contentHash;
        parentReleaseId = parentReleaseId == null ? "" : parentReleaseId;
        acceptedFromHashes = acceptedFromHashes == null ? List.of() : List.copyOf(acceptedFromHashes);
        businessPrompt = businessPrompt == null ? "" : businessPrompt;
        chatPrompt = chatPrompt == null ? "" : chatPrompt;
        sources = sources == null ? List.of() : List.copyOf(sources);
        chatSources = chatSources == null ? List.of() : List.copyOf(chatSources);
        skills = skills == null ? List.of() : List.copyOf(skills);
        routes = routes == null ? List.of() : List.copyOf(routes);
        grants = grants == null ? List.of() : List.copyOf(grants);
        revokedConnections = revokedConnections == null ? List.of() : List.copyOf(revokedConnections);
        toolRevisions = toolRevisions == null ? Map.of() : Map.copyOf(toolRevisions);
        revokedThrough = revokedThrough == null ? Map.of() : Map.copyOf(revokedThrough);
        connectionFingerprints = connectionFingerprints == null ? Map.of() : Map.copyOf(connectionFingerprints);
        sourceRevisions = sourceRevisions == null ? Map.of() : Map.copyOf(sourceRevisions);
    }

    // Keep the JSON compatible with #259 gateways (strict unknown-field handling).
    public static final String PINS_HEADER = "X-Skill-Connection-Pins";

    @Override @java.beans.Transient
    public boolean frozenConnections() { return frozenConnections; }

    PlatformConfig withFrozenConnections(boolean verified) {
        return new PlatformConfig(releaseId, releaseSeq, contentHash, parentReleaseId, acceptedFromHashes,
                businessPrompt, chatPrompt, sources, chatSources, skills, routes, grants, revokedConnections,
                toolRevisions, sourceRevisions, revokedThrough, connectionFingerprints, verified);
    }

    public static PlatformConfig disabled() {
        return new PlatformConfig("", 0, "", "", List.of(), "", "", List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of());
    }

    // Emergency revocations and draft connection revisions can change independently of publication.
    boolean samePayload(PlatformConfig next) {
        return businessPrompt.equals(next.businessPrompt) && chatPrompt.equals(next.chatPrompt)
                && sources.equals(next.sources) && chatSources.equals(next.chatSources)
                && skills.equals(next.skills) && routes.equals(next.routes) && grants.equals(next.grants)
                && toolRevisions.equals(next.toolRevisions);
    }

    boolean sameInitialProjection(PlatformConfig next) {
        return releaseSeq == 0 && next.releaseSeq == 0 && "initial".equals(releaseId)
                && next.acceptedFromHashes.equals(List.of(next.contentHash))
                && next.equals(new PlatformConfig(releaseId, 0, next.contentHash, parentReleaseId,
                    next.acceptedFromHashes, businessPrompt, chatPrompt, sources, chatSources, skills,
                    routes, grants, next.revokedConnections, toolRevisions, sourceRevisions, next.revokedThrough, connectionFingerprints, next.frozenConnections));
    }

    boolean revoked(String id, long revision) {
        return revokedConnections.contains(id) || revision <= revokedThrough.getOrDefault(id, -1L);
    }

    boolean hasRevokedSources() {
        return java.util.stream.Stream.concat(sources.stream(), chatSources.stream())
                .anyMatch(s -> revoked(s.id(), s.revision()));
    }

    public boolean managed() {
        return releaseSeq > 0 || !skills.isEmpty() || !routes.isEmpty()
                || (releaseSeq == 0 && !releaseId.isBlank() && contentHash.matches("[a-f0-9]{64}"));
    }

    public Optional<RuntimeManifest.Skill> skill(String id) {
        return skills.stream().filter(s -> s.id().equals(id)).findFirst();
    }

    public Optional<RuntimeManifest.Skill> route(String range) {
        if (range == null) return Optional.empty();
        return routes.stream().filter(r -> r.range().equals(range)).findFirst()
                .flatMap(route -> skill(route.skillId()));
    }
}
