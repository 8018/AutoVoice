package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetryEnvelopeV2;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * {@code POST /api/v2/telemetry/ingest}: reads the raw body (plain JSON or gzip), parses a
 * {@link TelemetryEnvelopeV2}, lets {@link BatchIngestPipeline#submit} validate/sanitize
 * and enqueue it, and answers 202 {@code {"accepted":true,"count":n}} without waiting for
 * the database. 400 invalid, 413 oversized, 503 queue full.
 */
@RestController
@RequestMapping("/api/v2/telemetry")
@ConditionalOnProperty(prefix = "autovoice.telemetry", name = {"enabled", "v2-enabled"},
        havingValue = "true")
public class TelemetryV2IngestController {

    /** Maximum accepted request body (compressed and decompressed). */
    public static final int MAX_BODY_BYTES = 2 * 1024 * 1024;

    private final BatchIngestPipeline pipeline;
    private final ObjectMapper objectMapper;

    public TelemetryV2IngestController(BatchIngestPipeline pipeline, ObjectMapper objectMapper) {
        this.pipeline = pipeline;
        this.objectMapper = objectMapper;
    }

    @PostMapping(path = "/ingest", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> ingest(HttpServletRequest request) {
        byte[] body;
        try {
            long declaredLength = request.getContentLengthLong();
            if (declaredLength > MAX_BODY_BYTES) {
                return error(HttpStatus.PAYLOAD_TOO_LARGE, "payload_too_large");
            }
            body = readLimited(request.getInputStream(), MAX_BODY_BYTES);
        } catch (BodyTooLargeException e) {
            return error(HttpStatus.PAYLOAD_TOO_LARGE, "payload_too_large");
        } catch (IOException e) {
            return error(HttpStatus.BAD_REQUEST, "invalid_body");
        }

        String contentEncoding = request.getHeader("Content-Encoding");
        byte[] json = body;
        if (contentEncoding != null && !contentEncoding.isBlank()) {
            String encoding = contentEncoding.trim().toLowerCase(Locale.ROOT);
            if (encoding.equals("gzip") || encoding.equals("x-gzip")) {
                try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(body))) {
                    json = readLimited(gzip, MAX_BODY_BYTES);
                } catch (BodyTooLargeException e) {
                    return error(HttpStatus.PAYLOAD_TOO_LARGE, "payload_too_large");
                } catch (IOException e) {
                    return error(HttpStatus.BAD_REQUEST, "invalid_gzip");
                }
            } else if (!encoding.equals("identity")) {
                return error(HttpStatus.BAD_REQUEST, "unsupported_content_encoding");
            }
        }

        TelemetryEnvelopeV2 envelope;
        try {
            JsonNode root = objectMapper.readTree(json);
            if (root == null || !root.isObject()) {
                return error(HttpStatus.BAD_REQUEST, "invalid_envelope");
            }
            JsonNode version = root.get("schemaVersion");
            if (version == null || !version.isIntegralNumber() || version.asInt() != 2) {
                return error(HttpStatus.BAD_REQUEST, "unsupported_schema_version");
            }
            envelope = objectMapper.treeToValue(root, TelemetryEnvelopeV2.class);
        } catch (Exception e) {
            return error(HttpStatus.BAD_REQUEST, "invalid_json");
        }
        if (envelope == null) {
            return error(HttpStatus.BAD_REQUEST, "invalid_envelope");
        }
        int count = envelope.events() == null ? 0 : envelope.events().size();
        if (count > BatchIngestPipeline.MAX_EVENTS_PER_SUBMIT) {
            return error(HttpStatus.BAD_REQUEST, "too_many_events");
        }
        try {
            var owner = UploadOwner.from(request);
            if (owner != null) envelope = owner.envelope(envelope);
            if (!pipeline.submit(envelope)) {
                return error(HttpStatus.SERVICE_UNAVAILABLE, "queue_full");
            }
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, "invalid_event");
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("accepted", true);
        response.put("count", count);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String code) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("accepted", false);
        response.put("error", code);
        return ResponseEntity.status(status).body(response);
    }

    private static byte[] readLimited(InputStream input, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) throw new BodyTooLargeException();
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static final class BodyTooLargeException extends IOException {
    }
}
