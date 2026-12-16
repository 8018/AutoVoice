package com.autovoice.server.skillmanager;

import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import static com.autovoice.server.skillmanager.StudioStore.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;

class GatewayProbeTest {
    @Test void acceptsOnlyNegotiatedCorrelatedCandidates() throws Exception {
        assertEquals("待复核", probe(true, false));
        assertEquals("失败", probe(true, true));
        assertEquals("失败", probe(false, false));
    }

    private String probe(boolean accepted, boolean stale) throws Exception {
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
                @Override public void onMessage(WebSocket socket, String text) {
                    try {
                        var frame = JSON.readTree(text);
                        var p = frame.path("payload");
                        if (frame.path("type").asText().equals("hello")) {
                            var ready = JSON.createObjectNode().put("type", "ready");
                            var caps = ready.putObject("payload").put("sessionId", "s").putArray("capabilities");
                            caps.add("text_recognition_v1");
                            if (accepted && p.path("capabilities").toString().contains("navigation_proposal_v1"))
                                caps.add("navigation_proposal_v1");
                            socket.send(ready.toString());
                            return;
                        }
                        var id = p.path("requestId").asText();
                        var reply = JSON.createObjectNode().put("type", "reply");
                        var body = reply.putObject("payload").put("requestId", id).put("kind", "navigation");
                        body.putObject("navigationProposal").put("kind", "RESOLVED").put("purpose","SEARCH")
                                .put("turnId", stale ? "wrong" : p.at("/navigationContext/turnId").asText())
                                .set("base", p.at("/navigationContext/base"));
                        ((com.fasterxml.jackson.databind.node.ObjectNode)body.path("navigationProposal"))
                                .putArray("stops").addObject().put("stopId","s").putArray("candidates")
                                .addObject().put("id","a").put("name","机场").put("evidenceRef","r").putObject("point");
                        socket.send(reply.toString());
                    } catch (Exception e) { socket.cancel(); }
                }
                @Override public void onClosing(WebSocket socket, int code, String reason) { socket.close(code, reason); }
            }));
            return new GatewayProbe(server.url("/ws").toString()).test(GatewayProbe.INPUTS.get(0),"local").status();
        }
    }
}
