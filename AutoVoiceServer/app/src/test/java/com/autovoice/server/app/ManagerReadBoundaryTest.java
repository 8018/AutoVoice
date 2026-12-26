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
        var classes = new ArrayList<ClassNode>();
        try (var files = Files.walk(Path.of(System.getProperty("server.api.skill-manager")))) {
            for (var file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
                var type = new ClassNode();
                new ClassReader(Files.readAllBytes(file)).accept(type, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                classes.add(type);
            }
        }
        var graph = new ReadGraph(classes);
        assertTrue(graph.roots.stream().filter(m -> m.owner.endsWith("/SkillPlatformController")).count() >= 19);
        assertTrue(graph.roots.stream().anyMatch(m -> m.owner.endsWith("/SkillPlatformRuntimeController")));
        graph.check(null);
    }

    static final class ReadGraph {
        private static final String MAPPING = Type.getDescriptor(
                org.springframework.web.bind.annotation.RequestMapping.class);
        private final Map<String, ClassNode> types = new HashMap<>();
        private final Map<Method, Set<Method>> graph = new HashMap<>();
        private final Set<Method> roots = new HashSet<>();

        ReadGraph(List<ClassNode> classes) {
            classes.forEach(type -> types.put(type.name, type));
            for (var type : classes) {
                for (var method : type.methods) {
                    var origin = new Method(type.name, method.name, method.desc);
                    if (readMapping(method.visibleAnnotations, new HashSet<>())) roots.add(origin);
                    var calls = graph.computeIfAbsent(origin, ignored -> new HashSet<>());
                    for (var op : method.instructions) {
                        if (op instanceof MethodInsnNode call) {
                            if (call.owner.equals("java/sql/Statement") && call.name.equals("execute")
                                    && op.getPrevious() instanceof LdcInsnNode arg
                                    && Set.of("PRAGMA busy_timeout=5000", "PRAGMA query_only=ON").contains(arg.cst)) continue;
                            calls.add(new Method(call.owner, call.name, call.desc));
                        } else if (op instanceof InvokeDynamicInsnNode lambda) {
                            for (var argument : lambda.bsmArgs) if (argument instanceof Handle target)
                                calls.add(new Method(target.getOwner(), target.getName(), target.getDesc()));
                        }
                    }
                }
            }
            classes.forEach(this::linkOverrides);
        }

        // Method-level @RequestMapping without a verb also handles GET. Resolve local
        // composed annotations from bytecode, without linking the two Boot applications.
        private boolean readMapping(List<AnnotationNode> annotations, Set<String> seen) {
            if (annotations == null) return false;
            for (var a : annotations) {
                if (GET.equals(a.desc)) return true;
                if (MAPPING.equals(a.desc)) {
                    if (a.values == null) return true;
                    int method = a.values.indexOf("method");
                    if (method < 0) return true;
                    var verbs = (List<?>) a.values.get(method + 1);
                    if (verbs.isEmpty() || verbs.stream().map(v -> ((String[]) v)[1])
                            .anyMatch(v -> v.equals("GET") || v.equals("HEAD"))) return true;
                }
                var meta = types.get(Type.getType(a.desc).getInternalName());
                if (meta != null && seen.add(a.desc) && readMapping(meta.visibleAnnotations, seen)) return true;
            }
            return false;
        }

        // A call (including a method reference) to an interface or base method may
        // reach any implementation. Include implementations inherited from a superclass.
        private void linkOverrides(ClassNode type) {
            var ancestors = new HashSet<String>();
            collect(type.name, ancestors);
            for (var owner : ancestors) {
                for (var declared : types.get(owner).methods) {
                    if (declared.name.startsWith("<") || (declared.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) != 0)
                        continue;
                    var base = new Method(owner, declared.name, declared.desc);
                    for (var candidate : ancestors) {
                        var impl = new Method(candidate, declared.name, declared.desc);
                        if (!impl.equals(base) && graph.containsKey(impl)) graph.get(base).add(impl);
                    }
                }
            }
        }

        private void collect(String name, Set<String> result) {
            var node = types.get(name);
            if (node == null || !result.add(name)) return;
            collect(node.superName, result);
            node.interfaces.forEach(i -> collect(i, result));
        }

        Set<String> getNames() {
            return roots.stream().map(Method::name).collect(java.util.stream.Collectors.toSet());
        }

        void check(String name) {
            assertReadOnly(graph, roots.stream().filter(m -> name == null || m.name.equals(name))
                    .collect(java.util.stream.Collectors.toSet()));
        }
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
