package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.skill.DeviceActionCatalog;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.skillmcp.SkillConfig;
import java.util.*;

/** Resolve the two gateway views against immutable history, never the editable head. */
record PublishedConnections(SkillPlatformStore store) {
    List<SkillConfig> read(RuntimeManifest manifest, Map<String, Long> revokedThrough) {
        store.legacy().requireTransaction();
        var configs = resolve(manifest, revokedThrough);
        var key = key(manifest);
        com.fasterxml.jackson.databind.JsonNode pins;
        try {
            pins = SkillPlatformModel.JSON.reader()
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(store.setting(key, "{}"));
        } catch (java.io.IOException failure) {
            throw SkillPlatformRules.conflict("发布连接指纹不可用");
        }
        for (var config : configs) {
            if (!config.fingerprint(manifest.releaseId()).equals(pins.path(config.id()).asText()))
                throw SkillPlatformRules.conflict("发布连接指纹不一致: " + config.id());
        }
        return configs;
    }

    static String key(RuntimeManifest manifest) {
        return key(manifest.releaseSeq(), manifest.releaseId());
    }

    private static String key(long seq, String releaseId) {
        return "platform_connection_pins_" + seq + "_" + releaseId;
    }

    /** The release can stay put while its published connections change availability. */
    record Version(String pins, Map<String, Long> revokedThrough) {}

    Version version(long seq, String releaseId) {
        store.legacy().requireTransaction();
        return new Version(store.setting(key(seq, releaseId), null), store.revocationWatermarks());
    }

    List<SkillConfig> resolve(RuntimeManifest manifest, Map<String, Long> revokedThrough) {
        var configs = new TreeMap<String, SkillConfig>();
        for (var group : List.of(manifest.sources(), manifest.chatSources())) {
            for (var source : group) {
                if (!source.connected() || DeviceActionCatalog.isVehicleSource(source.id())
                        || source.revision() <= revokedThrough.getOrDefault(source.id(), -1L)) continue;
                var row = store.connectionRevision(source.id(), Math.toIntExact(source.revision()));
                if (row == null || !row.enabled() || row.revoked() || row.mcpUrl().isBlank()
                        || !row.id().equals(source.id()) || row.revision() != source.revision()
                        || !row.scope().equals(source.scope()) || !Objects.equals(row.capabilities(), source.declarations())
                        || !row.credentialValid())
                    throw SkillPlatformRules.conflict("发布连接修订不可用: " + source.id());
                var config = new SkillConfig(row.id(), row.name(), row.description(), row.scope(), row.mcpUrl(),
                        row.authHeader(), row.authValue(), row.toolsJson(), true, row.revision(), row.capabilities(),
                        manifest.releaseId());
                if (configs.put(row.id(), config) != null) throw SkillPlatformRules.conflict("发布连接重复");
            }
        }
        return List.copyOf(configs.values());
    }

    boolean revokedBoth(RuntimeManifest active, RuntimeManifest pending) {
        var through = store.revocationWatermarks();
        return revoked(active, through) && revoked(pending, through);
    }

    boolean covers(Map<String, Long> frozen) {
        var current = store.revocationWatermarks();
        return frozen.entrySet().stream().allMatch(e -> current.getOrDefault(e.getKey(), -1L) >= e.getValue());
    }

    Map<String, String> candidateFingerprints(RuntimeManifest manifest) {
        var fingerprints = new TreeMap<String, String>();
        for (var group : List.of(manifest.sources(), manifest.chatSources())) {
            for (var source : group) {
                if (!source.connected() || DeviceActionCatalog.isVehicleSource(source.id())) continue;
                var row = store.connectionRevision(source.id(), Math.toIntExact(source.revision()));
                if (row != null) fingerprints.put(source.id(), new SkillConfig(row.id(), row.name(), row.description(),
                        row.scope(), row.mcpUrl(), row.authHeader(), row.authValue(), row.toolsJson(), row.enabled(),
                        row.revision(), row.capabilities()).fingerprint("candidate"));
            }
        }
        return fingerprints;
    }

    boolean revoked(RuntimeManifest manifest) {
        return revoked(manifest, store.revocationWatermarks());
    }

    static boolean revoked(RuntimeManifest manifest, Map<String, Long> through) {
        return java.util.stream.Stream.concat(manifest.sources().stream(), manifest.chatSources().stream())
                .anyMatch(s -> s.revision() <= through.getOrDefault(s.id(), -1L));
    }

    /** Only a replacement/removal release can follow this exact, degraded installation.
     * It never counts as an active receipt. */
    RuntimeManifest withoutRevoked(RuntimeManifest base, String business, String chat) {
        var through = store.revocationWatermarks();
        var removed = new HashSet<String>();
        for (var group : List.of(base.sources(), base.chatSources()))
            for (var s : group)
                if (s.revision() <= through.getOrDefault(s.id(), -1L)) removed.add(s.id());
        if (removed.isEmpty()) throw SkillPlatformRules.conflict("当前基线没有撤销连接");
        return RuntimeManifest.create(base.instanceId(), base.buildSha(), base.snapshotVersion(), base.publishedAt(),
                "revoked", business, chat,
                base.sources().stream().filter(s -> !removed.contains(s.id())).toList(),
                base.chatSources().stream().filter(s -> !removed.contains(s.id())).toList(),
                base.skills(), base.routes(), base.grants(), base.capabilities(),
                base.bindings().stream().filter(b -> !removed.contains(b.sourceId())).toList(),
                base.searchProvider(), base.policy(), base.model(), base.releaseSeq(), base.releaseId());
    }
}
