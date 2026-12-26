package com.autovoice.server.app;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.springframework.web.bind.annotation.*;

final class ReadDispatchTest {
    interface Query { void load(); }

    static class Write implements Query {
        java.sql.PreparedStatement sql;
        public void load() {
            try { sql.executeUpdate(); }
            catch (java.sql.SQLException failure) { throw new IllegalStateException(failure); }
        }
    }

    @RequestMapping(method = RequestMethod.GET)
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @interface Read {}

    static class Routes {
        Query query;
        Write write;
        @GetMapping void delegated() { query.load(); }
        @RequestMapping(method = RequestMethod.GET) void mapped() { write.load(); }
        @RequestMapping void unrestricted() { write.load(); }
        @Read void composed() { write.load(); }
        @GetMapping Runnable reference() { return query::load; }
        @PostMapping void command() { write.load(); }
    }

    @Test void checkCompiledRoutesIncludingMethodReferencesAndComposedAnnotations() throws IOException {
        var classes = new ArrayList<ClassNode>();
        for (var fixture : List.of(Query.class, Write.class, Read.class, Routes.class)) {
            var node = new ClassNode();
            try (var bytes = fixture.getResourceAsStream("/" + fixture.getName().replace('.', '/') + ".class")) {
                new ClassReader(bytes).accept(node, 0);
            }
            classes.add(node);
        }
        var graph = new ManagerReadBoundaryTest.ReadGraph(classes);
        assertEquals(Set.of("delegated", "mapped", "unrestricted", "composed", "reference"), graph.getNames());
        for (String root : graph.getNames()) {
            var error = assertThrows(AssertionError.class, () -> graph.check(root), root);
            assertTrue(error.getMessage().contains("PreparedStatement.executeUpdate"), error::getMessage);
        }
    }
}
