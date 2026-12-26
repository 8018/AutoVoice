package com.autovoice.server.app;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/** Follow GETs through the facade, helpers, lambdas and method references to effectful operations. */
final class ManagerReadBoundaryTest {
    private static final String GET = "Lorg/springframework/web/bind/annotation/GetMapping;";
    private record Method(String owner, String name, String descriptor) {
        @Override public String toString() { return owner.substring(owner.lastIndexOf('/') + 1) + "." + name; }
    }

    @Test void managerGetsAreReadOnly() throws Exception {
        var graph = new HashMap<Method, Set<Method>>();
        var roots = new HashSet<Method>();
        try (var files = Files.walk(Path.of(System.getProperty("server.api.skill-manager")))) {
            for (var file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
                var type = new ClassNode();
                new ClassReader(Files.readAllBytes(file)).accept(type, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                for (var method : type.methods) {
                    var origin = new Method(type.name, method.name, method.desc);
                    if (method.visibleAnnotations != null && method.visibleAnnotations.stream()
                            .anyMatch(a -> GET.equals(a.desc))) roots.add(origin);
                    var calls = new HashSet<Method>();
                    for (var op : method.instructions) {
                        if (op instanceof MethodInsnNode call) {
                            if (call.name.equals("execute") && op.getPrevious() instanceof LdcInsnNode arg
                                    && "PRAGMA busy_timeout=5000".equals(arg.cst)) continue;
                            calls.add(new Method(call.owner, call.name, call.desc));
                        } else if (op instanceof InvokeDynamicInsnNode lambda) {
                            for (var argument : lambda.bsmArgs) if (argument instanceof Handle target)
                                calls.add(new Method(target.getOwner(), target.getName(), target.getDesc()));
                        }
                    }
                    graph.put(origin, calls);
                }
            }
        }
        assertTrue(roots.stream().filter(m -> m.owner.endsWith("/SkillPlatformController")).count() >= 19);
        assertTrue(roots.stream().anyMatch(m -> m.owner.endsWith("/SkillPlatformRuntimeController")));
        assertReadOnly(graph, roots);
    }

    private static void assertReadOnly(Map<Method, Set<Method>> graph, Set<Method> roots) {
        var queue = new ArrayDeque<>(roots);
        var paths = new HashMap<Method, String>();
        roots.forEach(method -> paths.put(method, method.toString()));
        var violations = new TreeSet<String>();
        while (!queue.isEmpty()) {
            var origin = queue.remove();
            for (var target : graph.getOrDefault(origin, Set.of())) {
                if (paths.containsKey(target)) continue;
                var path = paths.get(origin) + " -> " + target;
                paths.put(target, path);
                if ((target.owner.startsWith("java/sql/") && (target.name.startsWith("execute")
                        && !target.name.equals("executeQuery") || target.name.equals("addBatch")))
                        || target.owner.endsWith("/SkillWebhookNotifier")
                        || target.owner.endsWith("/ReleaseProjection")
                        || target.name.equals("alignInitialBaselineBuild")) violations.add(path);
                else queue.add(target);
            }
        }
        assertTrue(violations.isEmpty(), "[ARCH-GUARD-S24] " + violations
                + " Remediation: move writes, publication and notifications to an explicit command.");
    }

    @Test void indirectEffectsAreRejected() {
        var get = new Method("Controller", "get", "()V");
        var helper = new Method("Catalog", "load", "()V");
        for (var effect : List.of(new Method("java/sql/PreparedStatement", "executeUpdate", "()I"),
                new Method("platform/SkillWebhookNotifier", "notifySkillChanged", "(Ljava/lang/String;)V"),
                new Method("platform/PlatformManifests", "alignInitialBaselineBuild", "()V"))) {
            var graph = Map.of(get, Set.of(helper), helper, Set.of(effect));
            var failure = assertThrows(AssertionError.class, () -> assertReadOnly(graph, Set.of(get)));
            assertTrue(failure.getMessage().contains("Controller.get -> Catalog.load -> " + effect));
        }
    }
}
