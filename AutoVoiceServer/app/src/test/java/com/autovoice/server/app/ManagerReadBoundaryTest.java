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
                if (type.name.endsWith("Controller")) {
                    for (var method : type.methods) for (var op : method.instructions) {
                        if (op instanceof LdcInsnNode constant && constant.cst instanceof String value)
                            assertFalse(value.equalsIgnoreCase("X-Skill-Service-Token"),
                                    "[ARCH-GUARD-S24] " + type.name + "." + method.name
                                    + " Remediation: consume the verified request role from AdminAuthInterceptor.");
                    }
                }
                classes.add(type);
            }
        }
        var graph = new ReadGraph(classes);
        assertTrue(graph.roots.stream().filter(m -> m.owner.endsWith("/SkillPlatformController")).count() >= 19);
        assertTrue(graph.roots.stream().anyMatch(m -> m.owner.endsWith("/SkillPlatformRuntimeController")));
        graph.check(null);
        graph.checkCommandProgress();
    }

    static final class ReadGraph {
        private static final String MAPPING = Type.getDescriptor(
                org.springframework.web.bind.annotation.RequestMapping.class);
        private final Map<String, ClassNode> types = new HashMap<>();
        private final Map<Method, Set<Method>> graph = new HashMap<>();
        private final Set<Method> roots = new HashSet<>();
        private final Set<Method> locking = new HashSet<>();
        private final Set<Method> commands = new HashSet<>();
        private static final String POST = Type.getDescriptor(org.springframework.web.bind.annotation.PostMapping.class);

        ReadGraph(List<ClassNode> classes) {
            classes.forEach(type -> types.put(type.name, type));
            for (var type : classes) {
                for (var method : type.methods) {
                    var origin = new Method(type.name, method.name, method.desc);
                    if (readMapping(method.visibleAnnotations, new HashSet<>())) roots.add(origin);
                    if (type.name.endsWith("/SkillPlatformReleaseCoordinator")
                            || type.name.endsWith("/PlatformManifests")
                            || (method.visibleAnnotations != null && method.visibleAnnotations.stream()
                                .anyMatch(a -> POST.equals(a.desc)) && type.name.endsWith("SkillPlatformController")))
                        commands.add(origin);
                    var calls = graph.computeIfAbsent(origin, ignored -> new HashSet<>());
                    if ((method.access & Opcodes.ACC_SYNCHRONIZED) != 0) locking.add(origin);
                    for (var op : method.instructions) {
                        if (op.getOpcode() == Opcodes.MONITORENTER) locking.add(origin);
                        if (op instanceof MethodInsnNode call) {
                            if (call.owner.startsWith("java/util/concurrent/locks/")
                                    && Set.of("lock", "lockInterruptibly", "tryLock", "writeLock", "readLock")
                                            .contains(call.name)) locking.add(origin);
                            if (call.owner.equals("java/sql/Statement") && call.name.equals("execute")
                                    && op.getPrevious() instanceof LdcInsnNode arg
                                    && Set.of("PRAGMA busy_timeout=5000", "PRAGMA query_only=ON").contains(arg.cst)) continue;
                            calls.add(new Method(call.owner, call.name, call.desc));
                        } else if (op instanceof InvokeDynamicInsnNode lambda) {
                            for (var argument : lambda.bsmArgs) if (argument instanceof Handle target) {
                                var callback = new Method(target.getOwner(), target.getName(), target.getDesc());
                                calls.add(callback);
                                // javac emits the Supplier immediately before the transaction call.
                                var next = op.getNext();
                                while (next != null && next.getOpcode() < 0) next = next.getNext();
                                if (next instanceof MethodInsnNode entry
                                        && Set.of("transaction", "withinTransaction", "serializedTransaction")
                                                .contains(entry.name)) locking.add(callback);
                            }
                        }
                    }
                }
            }
            // invokevirtual Child.read may have no Child.read declaration. Resolve the
            // symbolic receiver first, including method handles from invokedynamic.
            var targets = graph.values().stream().flatMap(Set::stream).distinct().toList();
            for (var target : targets) {
                if (target.name.startsWith("<") || graph.containsKey(target)) continue;
                var resolved = new HashSet<Method>();
                resolve(target.owner, target, resolved, new HashSet<>());
                if (!resolved.isEmpty()) graph.put(target, resolved);
            }
            classes.forEach(this::linkOverrides);
        }

        private void resolve(String owner, Method target, Set<Method> result, Set<String> visited) {
            var type = types.get(owner);
            if (type == null || !visited.add(owner)) return;
            var method = new Method(owner, target.name, target.descriptor);
            if (graph.containsKey(method)) {
                result.add(method);
                return;
            }
            resolve(type.superName, target, result, visited);
            // Include all candidate defaults. An implementation can arrive via another interface.
            type.interfaces.forEach(i -> resolve(i, target, result, visited));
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
                            .anyMatch(v -> v.equals("GET") || v.equals("HEAD") || v.equals("OPTIONS"))) return true;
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
            var selected = roots.stream().filter(m -> name == null || m.name.equals(name))
                    .collect(java.util.stream.Collectors.toSet());
            assertReadOnly(graph, selected);
            checkProgress(selected);
        }

        void checkCommandProgress() {
            assertFalse(commands.isEmpty());
            checkProgress(commands);
        }

        private void checkProgress(Set<Method> selected) {
            // A helper reachable with and without the lock must be checked in both contexts.
            record Step(Method method, boolean held) {}
            var visited = new HashSet<Step>();
            var queue = new ArrayDeque<Step>();
            selected.forEach(root -> queue.add(new Step(root, false)));
            while (!queue.isEmpty()) {
                var step = queue.remove();
                if (!visited.add(step)) continue;
                boolean held = step.held || locking.contains(step.method);
                for (var target : graph.getOrDefault(step.method, Set.of())) {
                    if (held && remote(step.method, target)) fail("[ARCH-GUARD-S24] " + step.method + " -> " + target
                            + " Remediation: move gateway polling and notifications outside locks and transactions, then recheck the snapshot.");
                    queue.add(new Step(target, held));
                }
            }
        }

        private static boolean remote(Method caller, Method method) {
            // A local stream predicate inside expected() is not a call across the client boundary.
            // Its body is still traversed under the lock, including HTTP calls and nested helpers.
            if (caller.owner.equals(method.owner) && method.name.startsWith("lambda$")) return false;
            return (method.owner.endsWith("/RuntimeManifestClient") && !method.name.equals("instanceIds")
                        && !method.name.startsWith("<"))
                    || method.name.equals("notifySkillChanged")
                    || (method.owner.equals("okhttp3/Call") && Set.of("execute", "enqueue").contains(method.name))
                    || (method.owner.equals("java/net/http/HttpClient") && method.name.startsWith("send"));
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
                        || target.owner.endsWith("/ReleaseWriter")
                        || target.name.equals("serializedTransaction")
                        || target.owner.endsWith("/ConnectionPinWriter")
                        || target.name.equals("alignInitialBaselineBuild")) violations.add(path);
                else queue.add(target);
            }
        }
        assertTrue(violations.isEmpty(), "[ARCH-GUARD-S24] " + violations
                + " Remediation: move writes, publication and notifications to an explicit command.");
    }

    static class PollRoutes {
        okhttp3.Call call;
        void poll() throws java.io.IOException { call.execute(); }
        @org.springframework.web.bind.annotation.GetMapping
        void unlocked() throws java.io.IOException { poll(); }
        @org.springframework.web.bind.annotation.GetMapping
        synchronized void synchronizedMethod() throws java.io.IOException { poll(); }
        @org.springframework.web.bind.annotation.GetMapping
        void block() throws java.io.IOException { synchronized (this) { poll(); } }
        @org.springframework.web.bind.annotation.GetMapping
        void explicit(java.util.concurrent.locks.Lock lock) throws java.io.IOException {
            lock.lock();
            try { poll(); } finally { lock.unlock(); }
        }
    }

    @Test void getMethodsMustNotSerializeRemoteObservations() throws Exception {
        var type = new ClassNode();
        try (var in = PollRoutes.class.getResourceAsStream("/" + Type.getInternalName(PollRoutes.class) + ".class")) {
            new ClassReader(in).accept(type, 0);
        }
        var graph = new ReadGraph(List.of(type));
        graph.check("unlocked");
        for (var method : List.of("block", "synchronizedMethod", "explicit")) {
            var failure = assertThrows(AssertionError.class, () -> graph.check(method));
            assertTrue(failure.getMessage().contains("Call.execute"));
        }
    }

    static class LockedSkillPlatformController {
        okhttp3.Call call;
        void poll() { try { call.execute(); } catch (java.io.IOException ignored) {} }
        @org.springframework.web.bind.annotation.PostMapping
        void refresh() { synchronized (this) { poll(); } }
    }

    static class TransactionalSkillPlatformController {
        void serializedTransaction(Runnable body) { body.run(); }
        void notifySkillChanged() {}
        @org.springframework.web.bind.annotation.PostMapping
        void retry() { serializedTransaction(() -> notifySkillChanged()); }
    }

    @Test void commandsCannotHoldAMonitorOrTransactionOverGatewayCalls() throws Exception {
        for (var fixture : List.of(LockedSkillPlatformController.class, TransactionalSkillPlatformController.class)) {
            var type = new ClassNode();
            try (var in = fixture.getResourceAsStream("/" + Type.getInternalName(fixture) + ".class")) {
                new ClassReader(in).accept(type, 0);
            }
            var graph = new ReadGraph(List.of(type));
            var failure = assertThrows(AssertionError.class, graph::checkCommandProgress);
            assertTrue(failure.getMessage().contains("[ARCH-GUARD-S24]"));
        }
    }

    interface Query { void load() throws java.sql.SQLException; }
    static class Write implements Query {
        java.sql.PreparedStatement sql;
        public void load() throws java.sql.SQLException { sql.executeUpdate(); }
    }
    static class Child extends Write {}
    interface DefaultQuery {
        default void change(java.sql.Statement sql) throws java.sql.SQLException { sql.executeUpdate("probe"); }
    }
    static class InheritsDefault implements DefaultQuery {}
    static class Routes {
        Child child;
        InheritsDefault inherited;
        @org.springframework.web.bind.annotation.GetMapping
        void view() throws java.sql.SQLException { child.load(); }
        @org.springframework.web.bind.annotation.GetMapping
        Query reference() { return child::load; }
        @org.springframework.web.bind.annotation.RequestMapping(method = org.springframework.web.bind.annotation.RequestMethod.OPTIONS)
        void options() throws java.sql.SQLException { inherited.change(null); }
    }

    @Test void inheritedConcreteCallsReferencesAndDefaultsCannotHideWrites() throws Exception {
        var classes = new ArrayList<ClassNode>();
        for (var type : List.of(Query.class, Write.class, Child.class, DefaultQuery.class, InheritsDefault.class, Routes.class)) {
            var node = new ClassNode();
            try (var in = type.getResourceAsStream("/" + Type.getInternalName(type) + ".class")) {
                new ClassReader(in).accept(node, 0);
            }
            classes.add(node);
        }
        var graph = new ReadGraph(classes);
        assertEquals(Set.of("view", "reference", "options"), graph.getNames());
        for (var name : graph.getNames()) {
            var error = assertThrows(AssertionError.class, () -> graph.check(name));
            assertTrue(error.getMessage().contains("executeUpdate"), error.getMessage());
        }
    }

    @Test void indirectEffectsAreRejected() {
        var get = new Method("Controller", "get", "()V");
        var helper = new Method("Catalog", "load", "()V");
        for (var effect : List.of(new Method("platform/ConnectionPinWriter", "freeze", "()V"),
                new Method("java/sql/PreparedStatement", "executeUpdate", "()I"),
                new Method("platform/SkillWebhookNotifier", "notifySkillChanged", "(Ljava/lang/String;)V"),
                new Method("platform/PlatformManifests", "alignInitialBaselineBuild", "()V"))) {
            var graph = Map.of(get, Set.of(helper), helper, Set.of(effect));
            var failure = assertThrows(AssertionError.class, () -> assertReadOnly(graph, Set.of(get)));
            assertTrue(failure.getMessage().contains("Controller.get -> Catalog.load -> " + effect));
        }
    }
}
