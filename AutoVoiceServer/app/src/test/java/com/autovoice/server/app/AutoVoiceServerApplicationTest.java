package com.autovoice.server.app;

import com.autovoice.server.evaluation.EvaluationApplication;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AutoVoiceServerApplicationTest {
    @Test
    void runModeSelectsOnlyTheRequestedSpringSource() {
        assertSame(AutoVoiceServerApplication.class, AutoVoiceServerApplication.applicationFor(""));
        assertSame(AutoVoiceServerApplication.class, AutoVoiceServerApplication.applicationFor("gateway"));
        assertSame(EvaluationApplication.class, AutoVoiceServerApplication.applicationFor("evaluation"));
        assertThrows(IllegalArgumentException.class, () -> AutoVoiceServerApplication.applicationFor("unknown"));
    }
}
