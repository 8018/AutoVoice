package com.autovoice.server.businesscatalog.tools;

import com.autovoice.server.contracts.FunctionTool;
import com.autovoice.server.contracts.ToolExecutor;
import com.autovoice.server.contracts.ToolExecutor.ToolProvider;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ToolProviderTest {
    @Test
    void providerAndExecutorCompile() {
        ToolProvider p = () -> List.of(new FunctionTool("a", "", "{}"));
        assertEquals(1, p.enabledTools().size());
        ToolExecutor e = (name, args) -> "ok:" + name;
        assertEquals("ok:a", e.execute("a", "{}"));
    }
}
