package com.autovoice.server.app;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.*;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import static org.objectweb.asm.Opcodes.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Guard the published surface, including type arguments, superclass, throws and protected members. */
class ServerPublicApiTest {

    @Test void skillConsumerLoadsBuiltinsWithoutBusinessCatalog(@TempDir Path dir) throws Exception {
        var source = dir.resolve("SkillConsumer.java");
        Files.writeString(source, """
                import com.autovoice.server.contracts.skill.DeviceActionCatalog;
                public class SkillConsumer {
                    public static String lookup() {
                        return DeviceActionCatalog.find("builtin-vehicle", "car_control").orElseThrow().description();
                    }
                }
                """);
        var paths = List.of("contracts", "contracts-tools", "contracts-skill").stream()
                .map(module -> System.getProperty(PREFIX + module)).toList();
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-classpath", String.join(File.pathSeparator, paths), source.toString()));
        var urls = new ArrayList<java.net.URL>();
        urls.add(dir.toUri().toURL());
        for (var path : paths) urls.add(Path.of(path).toUri().toURL());
        for (var type : List.of(com.fasterxml.jackson.databind.ObjectMapper.class,
                com.fasterxml.jackson.core.JsonParser.class, com.fasterxml.jackson.annotation.JsonInclude.class))
            urls.add(type.getProtectionDomain().getCodeSource().getLocation());
        try (var loader = new java.net.URLClassLoader(urls.toArray(java.net.URL[]::new),
                ClassLoader.getPlatformClassLoader())) {
            assertThrows(ClassNotFoundException.class,
                    () -> loader.loadClass("com.autovoice.server.businesscatalog.VehicleAgentTools"));
            assertEquals("控制车窗", loader.loadClass("SkillConsumer").getMethod("lookup").invoke(null));
        }
    }

    private static final String PREFIX = "server.api.";
    private static final Set<String> BOOT = Set.of("app", "skill-manager", "telemetry", "tts-server");

    private static Set<String> references(Path classes) {
        var types = new TreeSet<String>();
        var collector = new Remapper() {
            @Override public String map(String name) {
                types.add(name.replace('/', '.'));
                return name;
            }
        };
        try (var files = Files.walk(classes)) {
            for (var file : files.filter(p -> p.toString().endsWith(".class")).toList()) {
                var reader = new ClassReader(Files.readAllBytes(file));
                if (!visible(reader.getAccess())) continue;
                // ClassRemapper visits descriptors, generic signatures (including extends/implements),
                // annotations, declared exceptions and record components. Ignore private implementation.
                reader.accept(new ClassRemapper(ASM9, new ClassVisitor(ASM9) {
                    @Override public FieldVisitor visitField(int access, String name, String desc, String sig, Object value) {
                        return new FieldVisitor(ASM9) {};
                    }
                    @Override public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] errors) {
                        return new MethodVisitor(ASM9) {};
                    }
                }, collector) {
                    @Override public FieldVisitor visitField(int access, String name, String desc, String sig, Object value) {
                        return visible(access) ? super.visitField(access, name, desc, sig, value) : null;
                    }
                    @Override public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] errors) {
                        return visible(access) ? super.visitMethod(access, name, desc, sig, errors) : null;
                    }
                    @Override public void visitInnerClass(String name, String outer, String inner, int access) {}
                    @Override public void visitNestMember(String member) {}
                    @Override public void visitNestHost(String host) {}
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        assertFalse(types.isEmpty(), () -> "No public API inspected in " + classes);
        return types;
    }

    private static boolean visible(int access) {
        return (access & (ACC_PUBLIC | ACC_PROTECTED)) != 0;
    }

    private static final Map<String, Set<String>> SPLIT = splitContractConsumers();

    private static Map<String, Set<String>> splitContractConsumers() {
        try {
            var policy = ServerArchitectureGuardTest.locateRepoRoot().resolve("shared/architecture/module-graph.json");
            var modules = new com.fasterxml.jackson.databind.ObjectMapper().readTree(policy.toFile()).at("/server/modules");
            var result = new HashMap<String, Set<String>>();
            for (String library : List.of("contracts-asr", "contracts-tools", "contracts-dialogue")) {
                var consumers = new TreeSet<String>();
                modules.path(":" + library).path("directConsumers").forEach(n -> consumers.add(n.asText().substring(1)));
                if (consumers.isEmpty()) throw new AssertionError("Missing direct consumers for " + library);
                result.put(library, Set.copyOf(consumers));
            }
            return Map.copyOf(result);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // Check implementation references too. A library on the transitive classpath is not an import permit.
    @Test void splitContractsHaveExactlyTheDeclaredBytecodeConsumers() {
        var found = new TreeMap<String, Set<String>>();
        SPLIT.keySet().forEach(module -> found.put(module, new TreeSet<>()));
        for (var key : System.getProperties().stringPropertyNames()) {
            if (!key.startsWith(PREFIX)) continue;
            String consumer = key.substring(PREFIX.length());
            var classes = new com.tngtech.archunit.core.importer.ClassFileImporter()
                    .importPath(Path.of(System.getProperty(key)));
            for (var type : classes) for (var dep : type.getDirectDependenciesFromSelf()) {
                String target = dep.getTargetClass().getPackageName();
                if (!target.startsWith("com.autovoice.server.contracts.")) continue;
                String library = "contracts-" + target.substring("com.autovoice.server.contracts.".length()).split("[.]")[0];
                if (found.containsKey(library) && !library.equals(consumer)) found.get(library).add(consumer);
            }
        }
        assertEquals(SPLIT, found, "[ARCH-GUARD-S26] Remediation: remove unused edges and indirect contract imports.");
    }

    // Module ownership is determined by the actual class file, never by a shared package prefix.
    private static boolean published(String module, String type, String owner) {
        if (type.startsWith("java.") || module.equals(owner)) return true;
        if (owner != null) {
            if (SPLIT.containsKey(owner)) return SPLIT.get(owner).contains(module);
            if (BOOT.contains(module)) return true;
            if ("contracts".equals(owner)) return !module.equals("navigation-domain");
            return switch (module) {
                case "llm" -> owner.equals("agent-loop");
                case "skill-mcp" -> owner.equals("contracts-skill");
                case "navigation-model" -> Set.of("navigation-domain", "agent-loop").contains(owner);
                case "capability-navigation" -> Set.of("navigation-domain", "business-catalog").contains(owner);
                case "speech-classic" -> owner.equals("business-catalog");
                case "speech-qwen-omni" -> Set.of("agent-loop", "business-catalog").contains(owner);
                case "gateway" -> Set.of("session", "arbitration", "business-catalog",
                        "contracts-invite").contains(owner);
                default -> false;
            };
        }
        // Metadata is separate from the JSON tree/mapper. Framework types belong at integration edges.
        if (type.startsWith("com.fasterxml.jackson.annotation."))
            return Set.of("arbitration", "contracts", "contracts-dialogue", "contracts-skill", "telemetry").contains(module);
        if (type.equals("okhttp3.OkHttpClient"))
            return Set.of("app", "skill-manager", "tts-server").contains(module);
        if (type.equals("com.fasterxml.jackson.databind.JsonNode")) return module.equals("skill-manager");
        if (type.equals("com.fasterxml.jackson.databind.ObjectMapper"))
            return Set.of("skill-manager", "telemetry").contains(module);
        if (module.equals("content-safety")) return type.equals("com.autovoice.safety.ContentRules$Category");
        if (module.equals("gateway")) return type.startsWith("org.springframework.web.socket.");
        return BOOT.contains(module) && (type.startsWith("org.springframework.") || type.startsWith("jakarta."));
    }

    @Test void everyProductionModuleUsesOnlyPublishedTypes() throws Exception {
        var modules = new TreeMap<String, Path>();
        System.getProperties().stringPropertyNames().stream().filter(k -> k.startsWith(PREFIX))
                .forEach(k -> modules.put(k.substring(PREFIX.length()), Path.of(System.getProperty(k))));
        assertTrue(modules.keySet().containsAll(Set.of("contracts", "contracts-invite", "contracts-skill",
                "business-catalog", "skill-mcp", "llm", "app")));
        var owners = new HashMap<String, String>();
        for (var module : modules.entrySet()) {
            Path root = module.getValue();
            try (var files = Files.walk(root)) {
                files.filter(p -> p.toString().endsWith(".class")).forEach(p -> {
                    String name = root.relativize(p).toString().replace(File.separatorChar, '.').replaceFirst("\\.class$", "");
                    assertNull(owners.put(name, module.getKey()), name);
                });
            }
        }
        var violations = new ArrayList<String>();
        modules.forEach((name, path) -> references(path).forEach(type -> {
            if (!published(name, type, owners.get(type))) violations.add(name + " -> " + type);
        }));
        assertTrue(violations.isEmpty(), () -> "[ARCH-GUARD-S21] " + violations
                + " Remediation: move SDK adapters to integration boundaries and expose port types.");
    }

    @Test void catchesHiddenDependenciesButIgnoresPrivateCode(@TempDir Path dir) throws Exception {
        var file = dir.resolve("Probe.java");
        Files.writeString(file, """
                package probe;
                public class Probe extends java.util.ArrayList<foreign.Base> {
                    public Probe(foreign.Client client) {}
                    protected java.util.List<? extends foreign.Tree> values;
                    public void call() throws foreign.Failure {}
                    private foreign.Internal hidden;
                }
                """);
        var args = new ArrayList<>(List.of("-proc:none", "-d", dir.toString(), file.toString()));
        for (var name : List.of("Base", "Tree", "Failure", "Client", "Internal")) {
            var source = dir.resolve(name + ".java");
            Files.writeString(source, "package foreign; public class " + name + " extends Exception {}");
            args.add(source.toString());
        }
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
        var types = references(dir.resolve("probe"));
        types.removeIf(t -> published("llm", t, t.equals("probe.Probe") ? "llm" : null));
        assertEquals(Set.of("foreign.Base", "foreign.Client", "foreign.Tree", "foreign.Failure"), types);
        for (String module : List.of("llm", "skill-mcp", "contracts", "contracts-invite", "contracts-skill", "new-module")) {
            assertFalse(published(module, "okhttp3.OkHttpClient", null));
            assertFalse(published(module, "com.fasterxml.jackson.databind.JsonNode", null));
            assertFalse(published(module, "example.Catalog", "business-catalog"));
        }
    }

    private static String example(String module) {
        return switch (module) {
            case "agent-loop" -> "com.autovoice.server.agentloop.ToolSchemaCompactor.compact(java.util.List.of())";
            case "arbitration" -> "new com.autovoice.server.arbitration.ArbiterDecision(null,\"\",\"\").reply()";
            case "asr-gateway" -> "com.autovoice.server.asrgateway.AliyunTokenClient.create(\"\",\"\",\"\")";
            case "business-catalog" -> "com.autovoice.server.businesscatalog.VehicleAgentTools.arguments(\"{}\")";
            case "business-dialogue" -> "new com.autovoice.server.businessdialogue.BusinessTaskStore.Connection(\"a\",\"b\",\"c\").owner()";
            case "capability-navigation" -> "new com.autovoice.server.navigationcap.DeepSeekPlaceSearch(\"\")";
            case "climate-domain" -> "com.autovoice.server.climate.ClimateIntent.decode(\"{}\")";
            case "content-safety" -> "com.autovoice.server.safety.SafetyPolicy.parse(null)";
            case "contracts-tools" -> "new com.autovoice.server.contracts.tools.FunctionTool(\"f\",\"d\",\"{}\").name()";
            case "contracts-asr" -> "((com.autovoice.server.contracts.asr.StreamingAsrSession)null).finish()";
            case "contracts-dialogue" -> "com.autovoice.server.contracts.dialogue.Reply.ofText(\"ok\").text()";
            case "contracts" -> "com.autovoice.server.contracts.SlotValue.number(1).type()";
            case "contracts-invite" -> "com.autovoice.server.contracts.invite.ProviderPricing.deepSeek(1,1)";
            case "contracts-skill" -> "com.autovoice.server.contracts.skill.SkillRouter.isSupportedRange(\"test\")";
            case "gateway" -> "com.autovoice.server.gateway.GatewayOptions.builder().build().navigationTurns()";
            case "llm" -> "com.autovoice.server.llm.DeepSeekPricing.quote(123)";
            case "navigation-domain" -> "((com.autovoice.server.navigation.NavigationQuery)null).purpose()";
            case "navigation-model" -> "com.autovoice.server.navigationmodel.NavigationModelPolicy.INSTANCE.beforeAudio(null)";
            case "nlu-gateway" -> "com.autovoice.server.nlu.NluService.NONE.recognize(\"\")";
            case "session" -> "new com.autovoice.server.session.SessionRegistry().create(\"zh\")";
            case "skill-mcp" -> "((com.autovoice.server.skillmcp.McpSkillRegistry)null).currentSnapshot()";
            case "speech-classic" -> "new com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider(null,null,null)";
            case "speech-qwen-omni" -> "new com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProvider(null,null,null)";
            case "tts-gateway" -> "new com.autovoice.server.ttsgateway.RemoteTtsProvider(\"\")";
            default -> throw new AssertionError("Add a standalone consumer for " + module);
        };
    }

    @Test void onlyBillingConsumersCanCompileLedgerCalls(@TempDir Path dir) throws Exception {
        var probe = dir.resolve("CostVisibility.java");
        Files.writeString(probe, """
                import com.autovoice.server.contracts.cost.CostLedger;
                class CostVisibility {
                    CostLedger.Summary view(CostLedger ledger) { return ledger.costs(); }
                }
                """);
        var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        for (String module : List.of("contracts-invite", "arbitration", "session", "business-dialogue",
                "climate-domain", "asr-gateway")) {
            String cp = Files.readString(Path.of(System.getProperty("server.consumers"), module + ".cp"));
            var errors = new java.io.ByteArrayOutputStream();
            int result = compiler.run(null, null, errors, "-Werror", "-proc:none", "-classpath", cp, probe.toString());
            assertEquals(module.equals("contracts-invite") ? 0 : 1, result, module + " " + errors);
            if (result != 0) assertTrue(errors.toString().contains("CostLedger"), module);
        }
    }

    @Test void strictTypedConsumerRunsWithoutTheAppClasspath(@TempDir Path dir) throws Exception {
        String cp = Files.readString(Path.of(System.getProperty("server.consumers"), "contracts-skill.cp"));
        Path source = dir.resolve("TypedConsumer.java");
        try (var in = getClass().getResourceAsStream("/architecture/TypedConsumer.java")) {
            Files.copy(Objects.requireNonNull(in), source);
        }
        var errors = new java.io.ByteArrayOutputStream();
        var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        int code = compiler.run(null, null, errors, "-Xlint:all", "-Werror", "-proc:none",
                "-classpath", cp, "-d", dir.toString(), source.toString());
        assertEquals(0, code, () -> errors.toString());
        String withoutAnnotations = Arrays.stream(cp.split(File.pathSeparator))
                .filter(path -> !Path.of(path).getFileName().toString().startsWith("jackson-annotations-"))
                .collect(java.util.stream.Collectors.joining(File.pathSeparator));
        errors.reset();
        Path negative = Files.createDirectory(dir.resolve("no-annotations"));
        int missing = compiler.run(null, null, errors, "-Xlint:all", "-Werror", "-proc:none",
                "-classpath", withoutAnnotations, "-d", negative.toString(), source.toString());
        assertNotEquals(0, missing, "The negative control must detect missing annotation metadata");
        assertTrue(errors.toString().contains("JsonIgnoreProperties"), () -> errors.toString());
        var urls = new ArrayList<java.net.URL>();
        urls.add(dir.toUri().toURL());
        for (String path : Files.readString(Path.of(System.getProperty("server.consumers"), "skill.runtime"))
                .split(File.pathSeparator)) urls.add(Path.of(path).toUri().toURL());
        try (var loader = new java.net.URLClassLoader(
                urls.toArray(java.net.URL[]::new),
                ClassLoader.getPlatformClassLoader())) {
            loader.loadClass("TypedConsumer").getMethod("main", String[].class).invoke(null, (Object) new String[0]);
        }
    }

    @Test void eachLibraryCompilesForAnIsolatedJavaConsumer(@TempDir Path dir) throws Exception {
        var failures = new ArrayList<String>();
        var properties = System.getProperties();
        var libraryNames = properties.stringPropertyNames().stream().filter(k -> k.startsWith(PREFIX))
                .map(k -> k.substring(PREFIX.length())).filter(m -> !BOOT.contains(m)).sorted().toList();
        assertTrue(libraryNames.size() >= 24 && libraryNames.containsAll(SPLIT.keySet()));
        for (String module : libraryNames) {
            String cp = Files.readString(Path.of(System.getProperty("server.consumers"), module + ".cp"));
            Path output = Path.of(System.getProperty(PREFIX + module));
            var types = references(output);
            var calls = dir.resolve("Calls.java");
            Files.writeString(calls, PublicConsumer.source(output));
            var source = dir.resolve("Consumer.java");
            String port = module.equals("gateway")
                    ? "com.autovoice.server.gateway.TurnRecognizer recognition = (turn, text, context) -> "
                        + "java.util.concurrent.CompletableFuture.completedFuture(java.util.Optional.empty());"
                    : "";
            Files.writeString(source, "class Consumer { " + port + " Object use() throws Exception { return "
                    + example(module) + "; } }");
            var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
            try (var files = compiler.getStandardFileManager(null, null, null)) {
                var location = javax.tools.StandardLocation.CLASS_PATH;
                files.setLocationFromPaths(location, Arrays.stream(cp.split(File.pathSeparator)).map(Path::of).toList());
                var kind = javax.tools.JavaFileObject.Kind.CLASS;
                for (String type : types) {
                    if (type.startsWith("java.")) continue;
                    if (files.getJavaFileForInput(location, type, kind) == null)
                        failures.add(module + " missing " + type);
                }
                for (String forbidden : List.of("okhttp3.OkHttpClient", "com.fasterxml.jackson.databind.JsonNode"))
                    if (files.getJavaFileForInput(location, forbidden, kind) != null)
                        failures.add(module + " exports " + forbidden);
                if (module.equals("gateway") && files.getJavaFileForInput(location,
                        "com.autovoice.server.nlu.NluService", kind) != null)
                    failures.add("gateway exports NluService");
                if (!Set.of("contracts-invite", "gateway").contains(module)) {
                    for (String type : List.of("cost.CostLedger", "cost.CostLedger$Summary", "cost.CostLedger$Quote",
                            "cost.CostTicket", "cost.DeviceIdentity", "invite.ProviderPricing", "invite.InviteStore",
                            "invite.DeviceAccess"))
                        if (files.getJavaFileForInput(location, "com.autovoice.server.contracts." + type, kind) != null)
                            failures.add(module + " exposes " + type);
                }
                var diagnostics = new java.io.StringWriter();
                if (!compiler.getTask(diagnostics, files, null, List.of("-proc:none", "-Xlint:all", "-Werror", "-d", dir.toString()),
                        null, files.getJavaFileObjects(source, calls)).call()) failures.add(module + " " + diagnostics);
            }
        }
        assertTrue(failures.isEmpty(), () -> "[ARCH-GUARD-S22] " + failures
                + " Remediation: publish the required SPI or narrow the adapter signature.");
    }

    @Test void hiddenConstructorAndMethodOverloadsBreakRealConsumers(@TempDir Path dir) throws Exception {
        var producer = dir.resolve("Producer.java");
        var hidden = dir.resolve("Hidden.java");
        Files.writeString(hidden, "package internal; public class Hidden {}");
        Files.writeString(producer, """
                package probe;
                public class Producer {
                    public Producer(String id, String secret, String endpoint) {}
                    Producer(internal.Hidden client, String id, String secret) {}
                    public static byte[] encode(byte[] request) { return request; }
                    static byte[] encode(internal.Hidden request) { return null; }
                }
                """);
        var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertEquals(0, compiler.run(null, null, null, "-proc:none", "-d", dir.toString(),
                producer.toString(), hidden.toString()));
        var calls = dir.resolve("Calls.java");
        var generated = PublicConsumer.source(dir.resolve("probe"));
        assertTrue(generated.contains("new probe.Producer") && generated.contains("probe.Producer.encode"));
        Files.writeString(calls, generated);
        Files.delete(dir.resolve("internal/Hidden.class"));
        var errors = new java.io.ByteArrayOutputStream();
        assertNotEquals(0, compiler.run(null, null, errors, "-proc:none", "-classpath", dir.toString(),
                "-sourcepath", dir.resolve("missing").toString(), calls.toString()));
        assertTrue(errors.toString().contains("Hidden"), errors::toString);
    }

    @Test void modelConsumerNeedsNoJsonOrHttpLibrary(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("Consumer.java");
        Files.writeString(file, """
                import com.autovoice.server.llm.*;
                import com.autovoice.server.contracts.invite.ProviderPricing;
                class Consumer {
                    DeepSeekLlmProvider create(ModelTransport transport, ProviderPricing.Usage usage) {
                        ProviderPricing.settleDeepSeek(amount -> {}, usage);
                        DeepSeekPricing.quote(512);
                        return new DeepSeekLlmProvider(transport, "test", "http://localhost", null);
                    }
                }
                """);
        String cp = String.join(File.pathSeparator, List.of("contracts", "contracts-invite", "agent-loop", "llm")
                .stream().map(m -> System.getProperty(PREFIX + m)).toList());
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-classpath", cp, file.toString()));
    }
}
