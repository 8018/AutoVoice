package com.autovoice.server.skillmcp;

import com.fasterxml.jackson.databind.*;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/** Gateway-local authority across manager backup restores. One durable file per gateway.
 * No connection details, credentials or prompts are stored. */
record GatewayCheckpoint(long sequence, String releaseId, String hash, Map<String, Long> revokedThrough) {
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
        revokedThrough = Map.copyOf(revokedThrough);
        if (sequence < 0 || (sequence == 0 ? !releaseId.isEmpty() || !hash.isEmpty()
                : releaseId.isBlank() || !hash.matches("[a-f0-9]{64}")))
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
        if (path == null || Files.notExists(path)) return new GatewayCheckpoint(0, "", "", Map.of());
        try {
            return Objects.requireNonNull(JSON.readValue(Files.readAllBytes(path), GatewayCheckpoint.class));
        } catch (IOException failure) {
            throw new IllegalStateException("cannot read gateway checkpoint", failure);
        }
    }

    void verify(PlatformConfig config) {
        if (config.releaseSeq() < sequence || (sequence > 0 && sequence == config.releaseSeq()
                && (!releaseId.equals(config.releaseId()) || !hash.equals(config.contentHash()))))
            throw new IllegalArgumentException("release conflicts with durable checkpoint");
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
