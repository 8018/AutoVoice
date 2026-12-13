package com.autovoice.server.telemetry;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class QualityReducerTest {
    private QualityFact fact(String... pairs) {
        var r = new QualityReducer("a", "A", 100L, 200L);
        for (int i = 0; i < pairs.length; i += 2)
            r.add(i, pairs[i], null, null, pairs[i+1], null, false);
        return r.finish();
    }

    @Test void repeatedAndReversed() {
        var a = fact("tts_play_end","failed","execute","failed","tts_play_end","completed");
        var b = fact("execute","failed","tts_play_end","completed","tts_play_end","failed","execute","failed");
        assertEquals("execution", a.primary());
        assertEquals("failed", a.playback());
        assertEquals(a, b);
    }

    @Test void optionalStagesAndConflicts() {
        assertEquals("pending", fact("tts_play_start","").playback());
        assertEquals("interrupted", fact("tts_play_interrupted","").playback());
        assertEquals("duplicate", fact("execute","duplicate").execution());
        assertEquals("unknown", fact("execute","invalid").execution());
        assertEquals("mixed", fact("tts_cache_hit","","tts_cache_miss","").cache());
        var r = new QualityReducer("a", "", 10, 5L);
        r.add(1,"tts_play_end",null,null,"completed","failed",false);
        r.add(2,"cloud_arbiter",null,"llm",null,null,false);
        r.add(3,"cloud_arbiter",null,"cloud",null,null,false);
        assertTrue(r.finish().conflict());
        assertEquals("multiple",r.finish().route());
        assertEquals("invalid",r.finish().spanState());
        assertEquals("playback",r.finish().primary());
    }
}
