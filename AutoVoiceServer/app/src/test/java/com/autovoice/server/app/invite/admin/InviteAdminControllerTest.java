package com.autovoice.server.app.invite.admin;

import com.autovoice.server.app.invite.core.SqliteInviteStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.time.Clock;
import java.util.UUID;
import java.util.List;
import com.autovoice.server.contracts.invite.InviteStore;
import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.cost.CostLedger.*;
import static org.mockito.Mockito.*;

import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class InviteAdminControllerTest {
    @Test void protectedCostsWithStrictInputsAndResetReplayGuard() throws Exception {
        var store = mock(InviteStore.class);
        var ledger = mock(CostLedger.class);
        var token = UUID.randomUUID().toString();
        var mvc = MockMvcBuilders.standaloneSetup(new InviteAdminController(store, ledger, token)).build();
        String header = "X-Invite-Service-Token";
        String path = "/internal/invite/v1/costs";
        mvc.perform(get(path)).andExpect(status().isForbidden());
        mvc.perform(post(path + "/reset").header(header, token).with(r -> {
            r.setRemoteAddr("192.0.2.1");
            return r;
        })).andExpect(status().isForbidden());
        for (var body : List.of("{}", "{\"expectedCycle\":1}", "{\"expectedCycle\":1,\"confirmed\":false}",
                "{\"expectedCycle\":1.1,\"confirmed\":true}", "{\"expectedCycle\":1,\"confirmed\":\"true\"}")) {
            mvc.perform(post(path + "/reset").header(header, token).contentType("application/json").content(body))
                    .andExpect(status().isBadRequest());
        }
        String invoice = "{\"date\":\"2026-12-20\",\"service\":\"CHAT_ASR\",\"nanos\":6000000001}";
        for (var invalid : List.of("{}", invoice.replace("6000000001", "-1"), invoice.replace("20\"", "32\""),
                invoice.replace("6000000001", "1.5"), invoice.replace("CHAT_ASR", "UNKNOWN"))) {
            mvc.perform(post(path + "/invoice").header(header, token).contentType("application/json").content(invalid))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(store, ledger);
        mvc.perform(post(path + "/invoice").header(header, token).contentType("application/json").content(invoice))
                .andExpect(status().isOk());
        verify(ledger).invoice(new Invoice("2026-12-20", Service.CHAT_ASR, 6000000001L));
        var totals = new Totals(6000000001L, 2, 1, 0, 0, 0, 0, 0, 0);
        when(ledger.costs()).thenReturn(new Summary("2026-12-20", 1, 20000000000L, 100000000000L, totals, totals,
                0, false, List.of(), List.of(), List.of(new Invoice("2026-12-20", Service.CHAT_ASR, 6000000001L, 12L)), List.of()));
        mvc.perform(get(path).header(header, token)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.today.heldNanos").value(2))
                .andExpect(jsonPath("$.invoices[0].estimatedNanos").value(12));
        when(ledger.resetCosts(1)).thenReturn(true, false);
        for (int statusCode : List.of(200, 409)) {
            mvc.perform(post(path + "/reset").header(header, token).contentType("application/json")
                    .content("{\"confirmed\":true,\"expectedCycle\":1}")).andExpect(status().is(statusCode));
        }
    }

    @Test void lifecycle(@TempDir Path dir) throws Exception {
        var store = new SqliteInviteStore(dir.resolve("db"), Clock.systemUTC(), 100, 100, 100, 100);
        var token = UUID.randomUUID().toString();
        String header = "X-Invite-Service-Token";
        String root = "/internal/invite/v1";
        var mvc = MockMvcBuilders.standaloneSetup(new InviteAdminController(store, store, token)).build();
        mvc.perform(get(root + "/members")).andExpect(status().isForbidden());
        mvc.perform(get(root + "/members").header(header, token).with(r -> {
            r.setRemoteAddr("192.0.2.1");
            return r;
        })).andExpect(status().isForbidden());
        var created = mvc.perform(post(root + "/members").header(header, token)
                .contentType("application/json").content("{\"note\":\"test\"}"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse();
        var invite = new ObjectMapper().readTree(created.getContentAsByteArray());
        String code = invite.get("code").asText();
        var device = store.activate(code, UUID.randomUUID().toString(), "key", "phone");
        store.charge(device, 50, 10);
        mvc.perform(get(root + "/members").header(header, token))
                .andExpect(content().string(not(containsString(code))))
                .andExpect(jsonPath("$[0].voiceMillis").value(50))
                .andExpect(jsonPath("$[0].modelUnits").value(10));
        mvc.perform(post(root + "/members/{id}/replace", device.memberId()).header(header, token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").isNotEmpty());
        mvc.perform(post(root + "/invites/{id}/cancel", store.members().getFirst().inviteId()).header(header, token))
                .andExpect(jsonPath("$.ok").value(true));
        mvc.perform(post(root + "/devices/{id}/revoke", device.deviceId()).header(header, token))
                .andExpect(jsonPath("$.ok").value(true));
        mvc.perform(get(root + "/members").header(header, token))
                .andExpect(jsonPath("$[0].status").value("revoked"));
    }
}
