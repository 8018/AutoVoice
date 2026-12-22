package com.autovoice.server.app.invite.admin;

import com.autovoice.server.app.invite.core.SqliteInviteStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.time.Clock;
import java.util.UUID;

import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class InviteAdminControllerTest {
    @Test void lifecycle(@TempDir Path dir) throws Exception {
        var store = new SqliteInviteStore(dir.resolve("db"), Clock.systemUTC(), 100, 100, 100, 100);
        var token = UUID.randomUUID().toString();
        String header = "X-Invite-Service-Token";
        String root = "/internal/invite/v1";
        var mvc = MockMvcBuilders.standaloneSetup(new InviteAdminController(store, token)).build();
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
