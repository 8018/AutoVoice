package com.autovoice.server.app.invite.admin;

import com.autovoice.server.contracts.cost.CostLedger;

import com.autovoice.server.contracts.invite.*;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/internal/invite/v1")
@ConditionalOnProperty(name = "autovoice.invite.enabled", havingValue = "true")
public class InviteAdminController {
    private final InviteStore store;
    private final CostLedger ledger;
    private final String token;

    public InviteAdminController(InviteStore store, CostLedger ledger,
                                 @Value("${autovoice.invite.service-token:}") String token) {
        this.store = store;
        this.ledger = ledger;
        this.token = token;
    }

    @ModelAttribute
    void authorize(HttpServletRequest request, HttpServletResponse response) throws Exception {
        response.setHeader("Cache-Control", "no-store");
        String supplied = request.getHeader("X-Invite-Service-Token");
        if (token.isBlank() || supplied == null || !MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8))
                || !InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress()) {
            throw new SecurityException();
        }
    }

    @GetMapping("/costs")
    CostLedger.Summary costs() {
        return ledger.costs();
    }

    // Reject missing, fractional or coerced amounts and cycles before they reach the ledger.
    private static long integer(JsonNode input) {
        if (!input.isIntegralNumber() || !input.canConvertToLong() || input.longValue() < 0)
            throw new IllegalArgumentException();
        return input.longValue();
    }

    @PostMapping("/costs/invoice")
    Map<String, Boolean> invoice(@RequestBody JsonNode input) {
        String date = input.path("date").asText("");
        if (date.length() != 10) throw new IllegalArgumentException();
        try {
            LocalDate.parse(date);
        } catch (DateTimeParseException invalid) {
            throw new IllegalArgumentException();
        }
        var service = CostLedger.Service.valueOf(input.path("service").asText(""));
        ledger.invoice(new CostLedger.Invoice(date, service, integer(input.path("nanos"))));
        return Map.of("ok", true);
    }

    @PostMapping("/costs/reset")
    Map<String, Boolean> reset(@RequestBody JsonNode input) {
        var confirmation = input.path("confirmed");
        long cycle = integer(input.path("expectedCycle"));
        if (!confirmation.isBoolean() || !confirmation.booleanValue() || cycle == 0)
            throw new IllegalArgumentException();
        if (!ledger.resetCosts(cycle)) throw new InviteDenied("cycle_changed");
        return Map.of("ok", true);
    }

    @GetMapping("/members")
    List<MemberView> members() {
        return store.members();
    }

    record Create(String note) {}

    @PostMapping("/members")
    IssuedInvite create(@RequestBody Create request) {
        if (request.note() != null && request.note().length() > 120) throw new IllegalArgumentException();
        return store.create(request.note());
    }

    @PostMapping("/members/{id}/replace")
    IssuedInvite replace(@PathVariable("id") String id) {
        return store.replace(id);
    }

    @PostMapping("/invites/{id}/cancel")
    Map<String, Boolean> cancel(@PathVariable("id") String id) {
        if (!store.cancel(id)) throw new InviteDenied("invite_invalid");
        return Map.of("ok", true);
    }

    @PostMapping("/devices/{id}/revoke")
    Map<String, Boolean> revoke(@PathVariable("id") String id) {
        if (!store.revoke(id)) throw new InviteDenied("invite_invalid");
        return Map.of("ok", true);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<?> failure(Exception error) {
        int status = switch (error) {
            case SecurityException ignored -> 403;
            case InviteDenied ignored -> 409;
            case IllegalArgumentException ignored -> 400;
            case org.springframework.http.converter.HttpMessageNotReadableException ignored -> 400;
            default -> 503;
        };
        return ResponseEntity.status(status).body(Map.of("error", "invite_failed"));
    }
}
