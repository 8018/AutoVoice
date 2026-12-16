package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetryEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class QualityWindowTest {
    @TempDir Path tmp;
    SqliteTelemetryStore db;
    QualityQueryService service;
    QualityWindow window = new QualityWindow("A",1000,10000);

    @BeforeEach void setup() throws Exception {
        db = new SqliteTelemetryStore(tmp.resolve("db").toString());
        db.init();
        db.init();
        var mapper = new ObjectMapper();
        var data = mapper.readTree(Path.of("../../tools/voice_quality/g1.json").toFile());
        for (var r : data.get("rounds")) {
            var fields = new HashMap<String,Object>();
            fields.put("device_id","A");
            fields.put("source","button");
            fields.put("start_ms",r.get("start").asLong());
            if (!r.get("end").isNull()) fields.put("end_ms", r.get("end").asLong());
            db.upsertRound(r.get("id").asText(),fields);
        }
        for (var e : data.get("events")) {
            db.insertEvent(e.get(0).asText(), new TelemetryEvent(e.get(1).asText(),12000,"info",
                    mapper.convertValue(e.get(2), new com.fasterxml.jackson.core.type.TypeReference<>() {})));
        }
        service = new QualityQueryService(db);
    }

    @Test void g1() throws Exception {
        db.upsertRound("upper",Map.of("start_ms",10000,"source","button","device_id","A"));
        db.upsertRound("nav",Map.of("start_ms",1000,"source","navigation","device_id","A"));
        db.upsertRound("before",Map.of("start_ms",999,"source","button","device_id","A"));
        db.upsertRound("other",Map.of("start_ms",1000,"source","button","device_id","B"));
        db.upsertRound("missing",Map.of("created_ms",1000,"source","button","device_id","A"));
        var s = service.summary(window);
        assertEquals(6,s.get("total"));
        assertEquals(3L,s.get("abnormal"));
        assertEquals(1L,s.get("missingStart"));
        assertEquals(List.of("A","B"),s.get("devices"));
        var span = (Map<?,?>)s.get("span");
        assertEquals(300L,span.get("p50Ms"));
        assertEquals(500L,span.get("p95Ms"));
        assertEquals(500L,span.get("p99Ms"));
        assertEquals(1L,span.get("missing"));
        assertEquals(1L,((Map<?,?>)s.get("arbiter")).get("fallback"));
        assertEquals(1L,((Map<?,?>)s.get("playback")).get("pending"));
    }

    @Test void malformedJsonAndBounds() throws Exception {
        try (var c = java.sql.DriverManager.getConnection("jdbc:sqlite:"+tmp.resolve("db"));
             var st = c.createStatement()) {
            st.executeUpdate("INSERT INTO events(utterance_id,stage,ts_ms,level,payload_json) VALUES('E','execute',42,'info','{')");
        }
        var s = service.summary(window);
        assertEquals(1L,s.get("badPayloadRounds"));
        assertEquals(1L,((Map<?,?>)s.get("execution")).get("unknown"));
        assertEquals("valid",new QualityReducer("test","A",1,86400001L).finish().spanState());
        assertEquals("invalid",new QualityReducer("test","A",1,86400002L).finish().spanState());
        assertThrows(IllegalArgumentException.class, () -> new QualityFilter(Map.of("minMs","10","maxMs","10")));
    }

    @Test void exhaustedReadersAndSqliteTimeoutReleasePermits() throws Exception {
        var held = new java.util.concurrent.CountDownLatch(2);
        var release = new java.util.concurrent.CountDownLatch(1);
        var blocked = org.mockito.Mockito.mock(SqliteTelemetryStore.class);
        org.mockito.stubbing.Answer<java.sql.Connection> timeout = call -> {
            held.countDown();
            if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("release timeout");
            throw new java.sql.SQLException("interrupted","",9);
        };
        org.mockito.Mockito.when(blocked.qualityRead()).thenAnswer(timeout).thenAnswer(timeout)
                .thenAnswer(call -> db.qualityRead());
        var subject = new QualityQueryService(blocked);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            Runnable timedOut = () -> assertThrows(QualityQueryService.Busy.class, () -> subject.summary(window));
            var a = pool.submit(timedOut);
            var b = pool.submit(timedOut);
            try {
                assertTrue(held.await(5,java.util.concurrent.TimeUnit.SECONDS));
                assertThrows(QualityQueryService.Busy.class, () -> subject.summary(window));
            } finally {
                release.countDown();
            }
            a.get();
            b.get();
        }
        assertEquals(6,subject.summary(window).get("total"));
    }

    @Test void nearestRank() {
        assertNull(QualityAccumulator.rank(List.of(),50));
        assertEquals(1L,QualityAccumulator.rank(List.of(1L),99));
        var values = java.util.stream.LongStream.rangeClosed(1,100).boxed().toList();
        assertEquals(19L,QualityAccumulator.rank(values.subList(0,20),95));
        assertEquals(99L,QualityAccumulator.rank(values,99));
    }

    @Test void snapshotAndPages() {
        var key = service.summary(window).get("snapshot").toString();
        var filter = new QualityFilter(Map.of("playback","failed","minMs","200","maxMs","201"));
        var page = service.rounds(window,key,filter,1);
        assertEquals(1,page.total());
        assertEquals("B",page.items().getFirst().utteranceId());
        assertTrue(service.detail(window,key,"B").events().stream().anyMatch(e -> e.matched() && e.stage().equals("tts_play_end")));
        db.insertEvent("F",new TelemetryEvent("tts_play_end",10001,"info",Map.of("result","failed")));
        assertEquals(4L,service.summary(window).get("abnormal"));
        db.insertEvent("C",new TelemetryEvent("tts_play_end",10002,"info",Map.of("result","failed")));
        var both = service.summary(window).get("snapshot").toString();
        assertEquals(4,service.rounds(window,both,new QualityFilter(Map.of("abnormal","true")),1).total());
        assertThrows(QualityQueryService.Changed.class, () -> service.rounds(window,key,filter,1));
        for (int i=0;i<45;i++) db.upsertRound("row"+i,Map.of("start_ms",1000,"source","button","device_id","A"));
        var latest = service.summary(window).get("snapshot").toString();
        var all = new QualityFilter(Map.of());
        var first = service.rounds(window,latest,all,1);
        var last = service.rounds(window,latest,all,2);
        assertEquals(50,first.items().size());
        assertEquals(1,last.items().size());
        assertFalse(first.items().contains(last.items().getFirst()));
        assertTrue(service.rounds(window,latest,all,3).items().isEmpty());
    }
}
