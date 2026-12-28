package com.autovoice.server.evaluation;

import com.autovoice.server.app.BusinessToolAssembly.ReadSettings;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.skill.EvaluationContract.*;
import com.autovoice.server.skillmcp.ReadPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.autovoice.server.evaluation.ReactBaselineTest.*;
import static org.junit.jupiter.api.Assertions.*;

class EvaluationModeParityTest {
    private static final ReadSettings SETTINGS = new ReadSettings("enforce",true,true,
            ReadPolicy.replay("enforce",true,true,Clock.systemUTC()).approved());
    private static final String DATE = "datetime-src/"+D, WEATHER = "weather-src/"+W;
    private static final Map<String,Integer> TOMORROW = Map.of("offsetDays",1);
    private static final Map<String,String> CITY = Map.of("city","杭州");

    @Test void verifiedWednesdayContinuesInEveryMode() throws Exception {
        var replay = runMode("replay",Set.of());
        for (String mode : List.of("model","readonly")) {
            var result = runMode(mode,Set.of(DATE,WEATHER));
            assertEquals(trace(replay),trace(result));
            assertEquals(replay.reply(),result.reply());
            assertEquals(List.of(JSON.valueToTree(List.of(D)),JSON.valueToTree(List.of(W))),
                    events(result,"model").stream().map(e -> e.data().path("tools")).toList());
            assertEquals(List.of(D,W),events(result,"source").stream().map(Event::name).toList());
            assertEquals("d",events(result,"feedback").getFirst().data().path("id").asText());
            assertTrue(result.reply().path("text").asText().contains("小雨"));
        }
    }

    @Test void secondReadStillRequiresManagerApproval() throws Exception {
        var result = runMode("readonly",Set.of(DATE));
        assertEquals("failed",result.status());
        assertTrue(result.reasons().contains("not_approved"));
        assertFalse(result.reply().path("text").asText().contains("小雨"));
        assertEquals(0,events(result,"lease").getFirst().data().path("active").asInt(-1));
    }

    private static Result<JsonNode> runMode(String mode, Set<String> allowed) throws Exception {
        var date = Map.of("date","2026-12-16","weekday","星期三","timezone","Asia/Shanghai","offsetDays",1);
        var rain = weather(false);
        var d = message(call("d",D,TOMORROW));
        var w = message(call("w",W,CITY));
        var script = script(IF,F0,List.of(fixture(D,TOMORROW,date),fixture(W,CITY,rain)),d,w);
        boolean replay = "replay".equals(mode), readonly = "readonly".equals(mode);
        var run = new Run<JsonNode>("fixed","parity","candidate",catalog(),PROMPT,IF,script.context(),
                script.history(),mode,readonly ? JSON.createArrayNode() : script.fixtures(),F0,
                replay ? script.modelTurns() : JSON.createArrayNode(),Set.of(),allowed);
        try (var server = new MockWebServer()) {
            server.start();
            if (!replay) {
                enqueue(server,d);
                if (readonly) enqueue(server,new ReadResult(JSON.writeValueAsString(date),false));
                enqueue(server,w);
                if (readonly && allowed.contains(WEATHER)) enqueue(server,new ReadResult(rain.toString(),false));
            }
            server.enqueue(new MockResponse().setResponseCode(403));
            var runner = new EvaluationRunner(BUILD,"manager-key",server.url("/").toString(),
                    server.url("/model").toString(),"model-key",new OkHttpClient(),SETTINGS);
            var result = runner.run(run);
            assertEquals(replay ? 0 : readonly ? 2+allowed.size() : 2,server.getRequestCount(),result::toString);
            if (!replay) {
                assertEquals("/model",server.takeRequest().getPath());
                if (readonly) assertManagerRead(server,DATE,TOMORROW);
                assertEquals("/model",server.takeRequest().getPath());
                if (readonly && allowed.contains(WEATHER)) assertManagerRead(server,WEATHER,CITY);
            }
            return result;
        }
    }

    private static void enqueue(MockWebServer server, Object body) throws Exception {
        server.enqueue(new MockResponse().setHeader("Content-Type","application/json")
                .setBody(JSON.writeValueAsString(body)));
    }

    private static void assertManagerRead(MockWebServer server, String expected, Object arguments) throws Exception {
        var request = server.takeRequest();
        assertEquals("/api/internal/evaluations/read",request.getPath());
        assertEquals("Bearer manager-key",request.getHeader("Authorization"));
        var body = JSON.readTree(request.getBody().readUtf8());
        assertEquals("fixed",body.path("runId").asText());
        assertEquals(expected,body.path("source").asText()+"/"+body.path("name").asText());
        assertEquals(JSON.valueToTree(arguments),body.path("arguments"));
    }

    @Test void queuesAndPaidAttemptsShareOneDeadlineAndCancellation() {
        var now = new AtomicLong();
        var gate = new EvaluationGate(now::get);
        assertFalse(gate.isMetered());
        assertTrue(gate.tryStart());
        now.set(TimeUnit.SECONDS.toNanos(24));
        assertEquals(TimeUnit.SECONDS.toNanos(1),gate.remainingNanos().orElseThrow());
        assertTrue(gate.tryPaidStart());
        now.set(TimeUnit.SECONDS.toNanos(25));
        assertTrue(gate.expired());
        assertFalse(gate.tryPaidStart());
        assertThrows(StageGate.Revoked.class,gate::start);
        var cancelled = new EvaluationGate(now::get);
        cancelled.close();
        assertFalse(cancelled.expired());
        assertEquals(0,cancelled.remainingNanos().orElseThrow());
        assertFalse(cancelled.tryPaidStart());
    }
}
