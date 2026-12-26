package com.autovoice.server.skillmcp;

import com.fasterxml.jackson.databind.*;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/** Gateway-local authority across manager backup restores. One durable file per gateway.
 * No connection details, credentials or prompts are stored. */
record GatewayCheckpoint(long sequence, String releaseId, String hash, Map<String, Long> revokedThrough,
                         Map<String, Binding> bindings, boolean legacy) {
    record Binding(long revision, String fingerprint) {
        Binding {
            if (revision < 1 || !fingerprint.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("invalid connection checkpoint");
        }
    }

    private record Previous(long sequence, String releaseId, String hash, Map<String, Long> revokedThrough) {}

    private static final ObjectMapper JSON = com.fasterxml.jackson.databind.json.JsonMapper.builder()
            .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT).build();

    GatewayCheckpoint {
        bindings = Map.copyOf(bindings);
        if (legacy && !bindings.isEmpty() || bindings.keySet().stream().anyMatch(String::isBlank))
            throw new IllegalArgumentException("invalid connection history");
        revokedThrough = Map.copyOf(revokedThrough);
        if (sequence < 0 || (sequence == 0 && releaseId.isEmpty() ? !hash.isEmpty() || !bindings.isEmpty()
                : releaseId.isBlank() || !hash.matches("[a-f0-9]{64}") || sequence == 0 && !"initial".equals(releaseId)))
            throw new IllegalArgumentException("invalid release checkpoint");
        CredentialRevocations.validate(revokedThrough);
    }

    static Map<String, Long> watermarks(byte[] data) throws IOException {
        var tree = JSON.readTree(data);
        if (!tree.isObject()) throw new IOException("invalid revocation response");
        var result = new TreeMap<String, Long>();
        for (var fields = tree.fields(); fields.hasNext();) {
            var e = fields.next();
            var revision = e.getValue();
            if (!revision.isIntegralNumber() || !revision.canConvertToLong())
                throw new IOException("invalid revocation revision");
            result.put(e.getKey(), revision.longValue());
        }
        return Map.copyOf(result);
    }

    static GatewayCheckpoint load(Path path) {
        if (path == null || Files.notExists(path)) return new GatewayCheckpoint(0, "", "", Map.of(), Map.of(), false);
        try {
            byte[] bytes = Files.readAllBytes(path);
            if (JSON.readTree(bytes).has("bindings")) return JSON.readValue(bytes, GatewayCheckpoint.class);
            var old = Objects.requireNonNull(JSON.readValue(bytes, Previous.class));
            if (old.sequence() == 0 && !old.releaseId().isEmpty())
                throw new IllegalArgumentException("invalid legacy checkpoint");
            return new GatewayCheckpoint(old.sequence(), old.releaseId(), old.hash(), old.revokedThrough(),
                    Map.of(), true);
        } catch (IOException | RuntimeException failure) {
            throw new IllegalStateException("cannot read gateway checkpoint", failure);
        }
    }

    void verify(PlatformConfig config) {
        if (config.releaseSeq() < sequence || (sequence > 0 && sequence == config.releaseSeq()
                && (!releaseId.equals(config.releaseId()) || !hash.equals(config.contentHash()))))
            throw new IllegalArgumentException("release conflicts with durable checkpoint");
        if (legacy && !config.frozenConnections())
            throw new IllegalArgumentException("legacy checkpoint requires verified publication history");
        if (legacy || sequence != config.releaseSeq() || releaseId.isEmpty()) return;
        var expected = new HashMap<>(bindings);
        expected.entrySet().removeIf(entry -> entry.getValue().revision()
                <= config.revokedThrough().getOrDefault(entry.getKey(), 0L));
        if (!expected.equals(bindings(config)))
            throw new IllegalArgumentException("connection conflicts with durable checkpoint");
    }

    private static Map<String, Binding> bindings(PlatformConfig config) {
        var result = new TreeMap<String, Binding>();
        config.connectionFingerprints().forEach((id, fingerprint) ->
                result.put(id, new Binding(config.sourceRevisions().getOrDefault(id, 0L), fingerprint)));
        return result;
    }

    GatewayCheckpoint install(PlatformConfig config, Map<String, Long> denied) {
        verify(config);
        return new GatewayCheckpoint(config.releaseSeq(), config.releaseId(), config.contentHash(),
                denied, bindings(config), false);
    }

    GatewayCheckpoint merge(Map<String, Long> denied) {
        return new GatewayCheckpoint(sequence, releaseId, hash, denied, bindings, legacy);
    }

    boolean supersedes(GatewayCheckpoint disk) {
        if (disk.sequence > sequence || disk.revokedThrough.entrySet().stream().anyMatch(e ->
                revokedThrough.getOrDefault(e.getKey(), 0L) < e.getValue())) return false;
        if (disk.sequence < sequence || disk.releaseId.isEmpty()) return true;
        return disk.releaseId.equals(releaseId) && disk.hash.equals(hash)
                && (disk.legacy || disk.bindings.equals(bindings)
                    || disk.bindings.entrySet().stream().allMatch(e -> e.getValue().equals(bindings.get(e.getKey()))
                        || e.getValue().revision() <= revokedThrough.getOrDefault(e.getKey(), 0L)));
    }

    void save(Path path) {
        try {
            var parent = Files.createDirectories(path.toAbsolutePath().getParent());
            var temp = Files.createTempFile(parent, "skill-checkpoint-", ".tmp");
            try {
                Files.write(temp, JSON.writeValueAsBytes(this));
                try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) { channel.force(true); }
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException failure) {
            throw new IllegalStateException("cannot persist gateway checkpoint", failure);
        }
    }
}
