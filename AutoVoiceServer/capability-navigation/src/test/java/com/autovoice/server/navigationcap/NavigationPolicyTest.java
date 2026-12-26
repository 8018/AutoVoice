package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NavigationPolicyTest {
    @Test void recallLimitAffectsActualSourceRequest() throws Exception {
        var schema = "{\"type\":\"object\",\"properties\":{\"limit\":{\"type\":\"integer\"},\"keywords\":{\"type\":\"string\"}}}";
        var tool = new FunctionTool("maps_text_search", "", schema);
        for (var policy : java.util.List.of(NavigationSearchPolicy.DEFAULT,
                new NavigationSearchPolicy(5, 5, 25, 5000, 50000, 400, 1000))) {
            var recorded = new AtomicReference<String>();
            var facade = new NavigationToolFacade(Map.of(tool.name(), tool), (name, args) -> {
                recorded.set(args);
                return "{\"pois\":[]}";
            }, true, policy);
            facade.resolve("{\"destinations\":[\"北京南站\"],\"city\":\"北京\"}");
            assertEquals(policy.recallLimit(), new ObjectMapper().readTree(recorded.get()).path("limit").asInt());
        }
        assertThrows(IllegalArgumentException.class, () -> new NavigationSearchPolicy(0,5,25,5000,50000,400,1000));
    }
}
