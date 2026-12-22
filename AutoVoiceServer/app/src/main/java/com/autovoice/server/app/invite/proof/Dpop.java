package com.autovoice.server.app.invite.proof;

import com.autovoice.server.contracts.invite.InviteDenied;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.*;
import java.util.Base64;

final class Dpop {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

    record Proof(String jkt, String nonce, String jti, long iat) {}

    static JsonNode object(byte[] bytes) throws IOException {
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        JsonNode node = JSON.readTree(text);
        require(node.isObject());
        return node;
    }

    static Proof verify(String compact, String target, String token) {
        try {
            require(compact != null && compact.length() <= 4096);
            String[] parts = compact.split("\\.", -1);
            require(parts.length == 3);
            JsonNode header = object(decode(parts[0]));
            require(header.size() == 3 && "dpop+jwt".equals(header.path("typ").textValue())
                    && "ES256".equals(header.path("alg").textValue()));
            JsonNode key = header.path("jwk");
            require(key.isObject() && key.size() == 4 && "EC".equals(key.path("kty").textValue())
                    && "P-256".equals(key.path("crv").textValue()));
            String x = key.path("x").textValue();
            String y = key.path("y").textValue();
            ECPoint point = new ECPoint(coordinate(x), coordinate(y));
            AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
            params.init(new ECGenParameterSpec("secp256r1"));
            ECPublicKeySpec spec = new ECPublicKeySpec(point, params.getParameterSpec(ECParameterSpec.class));
            Signature verifier = Signature.getInstance("SHA256withECDSAinP1363Format");
            verifier.initVerify(KeyFactory.getInstance("EC").generatePublic(spec));
            verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            byte[] signature = decode(parts[2]);
            require(signature.length == 64 && verifier.verify(signature));

            JsonNode body = object(decode(parts[1]));
            require("POST".equals(body.path("htm").textValue()) && target.equals(body.path("htu").textValue()));
            require(token == null ? !body.has("ath") : hash(token).equals(body.path("ath").textValue()));
            JsonNode time = body.path("iat");
            require(time.isIntegralNumber() && time.canConvertToLong());
            String nonce = body.path("nonce").textValue();
            String jti = body.path("jti").textValue();
            require(nonce != null && nonce.length() == 43 && jti != null && !jti.isBlank() && jti.length() <= 128);
            String canonical = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + x + "\",\"y\":\"" + y + "\"}";
            return new Proof(hash(canonical), nonce, jti, time.longValue());
        } catch (GeneralSecurityException | IOException | IllegalArgumentException ex) {
            throw new InviteDenied("invalid_proof");
        }
    }

    private static BigInteger coordinate(String input) {
        byte[] bytes = decode(input);
        require(bytes.length == 32);
        return new BigInteger(1, bytes);
    }

    private static byte[] decode(String input) {
        require(input != null);
        byte[] decoded = Base64.getUrlDecoder().decode(input);
        require(ENCODER.encodeToString(decoded).equals(input));
        return decoded;
    }

    private static String hash(String input) throws NoSuchAlgorithmException {
        return ENCODER.encodeToString(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
    }

    private static void require(boolean ok) {
        if (!ok) throw new InviteDenied("invalid_proof");
    }
}
