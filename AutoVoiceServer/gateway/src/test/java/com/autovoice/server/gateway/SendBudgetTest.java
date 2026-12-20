package com.autovoice.server.gateway;

import java.io.IOException;
import java.util.HashMap;
import org.junit.jupiter.api.Test;

import static org.apache.tomcat.websocket.Constants.BLOCKING_SEND_TIMEOUT_PROPERTY;
import static org.junit.jupiter.api.Assertions.*;

class SendBudgetTest {
    @Test void queueTimeReducesOnlyThisSendAndExceptionsRestoreTheOriginalLimit() throws Exception {
        var properties = new HashMap<String, Object>();
        String key = BLOCKING_SEND_TIMEOUT_PROPERTY;
        GatewayDownlink.withSendBudget(properties, 1, () -> assertEquals(1L, properties.get(key)));
        assertTrue(properties.isEmpty());
        properties.put(key, 20_000L);
        assertThrows(IOException.class, () -> GatewayDownlink.withSendBudget(properties, 123_500_000L, () -> {
            assertEquals(124L, properties.get(key));
            throw new IOException();
        }));
        assertEquals(20_000L, properties.get(key));
        properties.put(key, 50L);
        GatewayDownlink.withSendBudget(properties, 123_500_000L, () -> assertEquals(50L, properties.get(key)));
        assertThrows(IOException.class, () -> GatewayDownlink.withSendBudget(properties, 0, () -> fail("expired")));
        assertEquals(50L, properties.get(key));
    }
}
