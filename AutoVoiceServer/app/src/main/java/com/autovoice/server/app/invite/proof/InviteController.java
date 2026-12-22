package com.autovoice.server.app.invite.proof;

import com.autovoice.server.contracts.invite.InviteDenied;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

import static com.autovoice.server.app.invite.proof.InviteProofService.BASE;

@RestController
@ConditionalOnProperty(name = "autovoice.invite.enabled", havingValue = "true")
public final class InviteController {
    private final InviteProofService service;

    public InviteController(InviteProofService service) {
        this.service = service;
    }

    @PostMapping({BASE + "challenge", BASE + "activate", BASE + "token", BASE + "ticket"})
    public ResponseEntity<?> post(HttpServletRequest request) {
        String path = request.getRequestURI();
        boolean activation = (BASE + "activate").equals(path);
        try {
            service.limitRequest(request.getRemoteAddr(), activation);
            JsonNode body = body(request);
            String proof = single(request, "DPoP");
            Map<String, Object> result = switch (path) {
                case BASE + "challenge" -> service.challenge();
                case BASE + "activate" -> service.activate(field(body, "code"), field(body, "installationId"),
                        body.has("alias") ? field(body, "alias") : "", proof);
                case BASE + "token" -> service.token(field(body, "deviceId"), field(body, "scope"), proof);
                case BASE + "ticket" -> service.ticket(single(request, "Authorization"), proof);
                default -> throw new InviteDenied("invalid_proof");
            };
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
        } catch (InviteDenied ex) {
            return switch (ex.code()) {
                case "rate_limited", "quota_exceeded" -> error(429, ex.code());
                case "invalid_proof", "invalid_token", "invalid_ticket", "invite_invalid", "device_revoked" ->
                        activation ? error(400, "invite_invalid")
                                : error("device_revoked".equals(ex.code()) ? 403 : 401, ex.code());
                default -> error(503, "service_unavailable");
            };
        } catch (RuntimeException ex) {
            return error(503, "service_unavailable");
        }
    }

    private static JsonNode body(HttpServletRequest request) {
        String type = request.getContentType();
        if (type == null || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].trim())) {
            throw new InviteDenied("invalid_proof");
        }
        try {
            byte[] bytes = request.getInputStream().readNBytes(4097);
            if (bytes.length > 4096) throw new InviteDenied("invalid_proof");
            return Dpop.object(bytes);
        } catch (IOException ex) {
            throw new InviteDenied("invalid_proof");
        }
    }

    private static String single(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        if (!values.hasMoreElements()) return null;
        String value = values.nextElement();
        if (values.hasMoreElements()) throw new InviteDenied("invalid_proof");
        return value;
    }

    private static String field(JsonNode body, String name) {
        String value = body.path(name).textValue();
        if (value == null || value.length() > 256) throw new InviteDenied("invalid_proof");
        return value;
    }

    private static ResponseEntity<?> error(int status, String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("error", code));
    }
}
