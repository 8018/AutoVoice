package com.autovoice.server.navigation;

import com.autovoice.server.agentloop.AgentToolCall;
import com.autovoice.server.agentloop.AgentToolResult;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NavigationReadonlyProjectionTest {
    @Test void readonlyResolutionCannotBecomeDestinationSelectionEvenIfCoordinatesArePresent() {
        var result=NavigationCandidateReplies.fromResolution("""
            {"readOnly":true,"message":"属性结果仅供只读核验","destinations":[{"query":"商场","candidates":[{"poiname":"公开商场","lat":39.9,"lon":116.4}]}]}
            """).orElseThrow();
        assertNull(result.intent());assertTrue(result.text().contains("只读"));
    }
    @Test void candidateMarkersCannotBeStrippedBySingleOrMultiStopProjection() {
        for(String marker:java.util.List.of("\"readOnly\":true","\"synthetic\":true","\"attributeVerification\":{}")) {
            String stop="{\"query\":\"商场\",\"candidates\":[{\"poiname\":\"公开商场\",\"lat\":39.9,\"lon\":116.4,"+marker+"}]}";
            for(String stops:java.util.List.of(stop,stop+","+stop)) {
                var result=NavigationCandidateReplies.fromResolution("{\"destinations\":["+stops+"]}").orElseThrow();
                assertNull(result.intent(),marker+" must survive both projection shapes");
            }
        }
    }
}
