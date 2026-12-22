package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.invite.CostLedger;
import com.autovoice.server.contracts.invite.IssuedInvite;
import com.fasterxml.jackson.databind.JsonNode;
import com.autovoice.server.contracts.invite.MemberView;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import okhttp3.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.Proxy;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/admin/invite")
public class InviteProxyController {
    private final AdminSessionStore sessions;
    private final String origin;
    private final String token;
    private final String adminOrigin;
    private final OkHttpClient client = new OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(5, TimeUnit.SECONDS).build();
    private final ObjectMapper json = new ObjectMapper();

    public InviteProxyController(AdminSessionStore sessions,
            @Value("${autovoice.invite.service-origin:}") String origin,
            @Value("${autovoice.invite.service-token:}") String token,
            @Value("${autovoice.invite.admin-origin:}") String adminOrigin) {
        this.adminOrigin = adminOrigin;
        this.sessions = sessions;
        this.origin = origin;
        this.token = token;
    }

    @ModelAttribute
    void authorize(@CookieValue(name = AdminController.COOKIE_NAME, required = false) String cookie,
                   HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        if (!sessions.validate(cookie)) throw new SecurityException();
        String expected = !adminOrigin.isBlank() ? adminOrigin : UriComponentsBuilder.fromUriString(request.getRequestURL().toString())
                .replacePath(null).build().toUriString();
        String source = request.getHeader("Origin");
        boolean write = "POST".equals(request.getMethod());
        boolean invalidOrigin = "null".equals(source) || !expected.equals(source);
        if (((write || source != null) && invalidOrigin)
                || (write && !"1".equals(request.getHeader("X-Invite-CSRF")))) {
            throw new SecurityException();
        }
    }

    @GetMapping("/costs")
    ResponseEntity<?> costs() {
        return forward("/costs", null, CostLedger.Summary.class);
    }

    record Invoice(JsonNode date, JsonNode service, JsonNode nanos) {}
    record Reset(JsonNode expectedCycle, JsonNode confirmed) {}

    @PostMapping("/costs/invoice")
    ResponseEntity<?> invoice(@org.springframework.web.bind.annotation.RequestBody Invoice input) {
        return forward("/costs/invoice", input, Result.class);
    }

    @PostMapping("/costs/reset")
    ResponseEntity<?> reset(@org.springframework.web.bind.annotation.RequestBody Reset input) {
        return forward("/costs/reset", input, Result.class);
    }

    @GetMapping("/members")
    ResponseEntity<?> members() {
        return forward("/members", null, MemberView[].class);
    }

    record Create(String note) {}
    record Result(boolean ok) {}

    @PostMapping("/members")
    ResponseEntity<?> create(@org.springframework.web.bind.annotation.RequestBody Create input) {
        return forward("/members", input, IssuedInvite.class);
    }

    @PostMapping("/members/{id}/replace")
    ResponseEntity<?> replace(@PathVariable("id") UUID id) {
        return forward("/members/" + id + "/replace", Map.of(), IssuedInvite.class);
    }

    @PostMapping("/devices/{id}/revoke")
    ResponseEntity<?> revoke(@PathVariable("id") UUID id) {
        return forward("/devices/" + id + "/revoke", Map.of(), Result.class);
    }

    @PostMapping("/invites/{id}/cancel")
    ResponseEntity<?> cancel(@PathVariable("id") UUID id) {
        return forward("/invites/" + id + "/cancel", Map.of(), Result.class);
    }

    private ResponseEntity<?> forward(String path, Object body, Class<?> type) {
        if (token.isBlank() || !origin.matches("https?://(127[.]0[.]0[.]1|\\[::1])(:[0-9]{1,5})?")) {
            return failure(503);
        }
        try {
            Request.Builder request = new Request.Builder().url(origin + "/internal/invite/v1" + path)
                    .header("X-Invite-Service-Token", token);
            if (body != null) {
                request.post(okhttp3.RequestBody.create(json.writeValueAsBytes(body), MediaType.get("application/json")));
            }
            try (Response response = client.newCall(request.build()).execute()) {
                if (response.code() == 400 || response.code() == 409) return failure(response.code());
                if (response.code() != 200 || response.body() == null) return failure(503);
                return ResponseEntity.ok(json.readValue(response.body().byteStream(), type));
            }
        } catch (Exception ignored) {
            return failure(503);
        }
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<?> rejected(Exception error) {
        return failure(error instanceof SecurityException ? 403 : 400);
    }

    private ResponseEntity<?> failure(int status) {
        return ResponseEntity.status(status).body(Map.of("error", "invite_failed"));
    }
}
