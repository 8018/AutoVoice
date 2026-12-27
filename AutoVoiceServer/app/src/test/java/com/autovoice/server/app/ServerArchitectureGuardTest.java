package com.autovoice.server.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Bytecode-level architecture guards for AutoVoiceServer.
 * Replaces fragile raw-text regex checks and freezes legacy debt via one-way baselines.
 */
class ServerArchitectureGuardTest {
    @Test
    void evaluationConsumerCompilesWithOnlyDeclaredApi(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        var source = dir.resolve("Consumer.java");
        Files.writeString(source, """
                import com.autovoice.server.contracts.skill.EvaluationContract.*;
                import java.util.*;
                public class Consumer {
                    public static void run() {
                        var list = new LinkedList<>(List.of("x"));
                        var map = new TreeMap<>(Map.of("x","y"));
                        var array = new ArrayList<>(list);
                        var event = new Event<>("test", 1, "s", "n", list);
                        var read = new Read<>("id", "source", "test", map);
                        var other = new Event<>("test", 1, "s", "n", array);
                        var nested = new Event<>("test", 1, "s", "n", List.of(map));
                        list.clear();
                        map.clear();
                        array.clear();
                        LinkedList<String> snapshot = event.data();
                        TreeMap<String,String> arguments = read.arguments();
                        ArrayList<String> data = other.data();
                        TreeMap<String,String> child = nested.data().getFirst();
                        snapshot.clear();
                        arguments.clear();
                        data.clear();
                        child.clear();
                        if (!event.data().equals(List.of("x")) || !other.data().equals(List.of("x"))
                                || !read.arguments().equals(Map.of("x","y"))
                                || !nested.data().equals(List.of(Map.of("x","y")))) throw new AssertionError();
                    }
                }
                """);
        var api = List.of(com.autovoice.server.contracts.SessionContext.class,
                com.autovoice.server.contracts.skill.EvaluationContract.class);
        var paths = new ArrayList<String>();
        for (var type : api) paths.add(Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        int result = javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-Xlint:all", "-Werror", "-classpath", String.join(java.io.File.pathSeparator, paths), source.toString());
        assertTrue(result == 0, "[ARCH-GUARD-S18] Remediation: keep consumer signatures codec independent.");
        try (var loader = new java.net.URLClassLoader(new java.net.URL[]{dir.toUri().toURL()}, getClass().getClassLoader())) {
            loader.loadClass("Consumer").getMethod("run").invoke(null);
        }
    }

    @Test
    void registrySnapshotCompilesWithoutBusinessCatalog(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        var source = dir.resolve("RegistryConsumer.java");
        Files.writeString(source, """
                import com.autovoice.server.skillmcp.McpSkillRegistry;
                import com.autovoice.server.contracts.tools.FunctionTool.CapabilityDescriptor;
                import com.autovoice.server.contracts.skill.RuntimeManifest;
                import com.autovoice.server.skillmcp.SkillPlatformClient;
                import com.autovoice.server.skillmcp.McpToolException;
                class RegistryConsumer {
                    SkillPlatformClient platform() { return new SkillPlatformClient("", ""); }
                    RuntimeException failed() { return new McpToolException("error"); }
                    CapabilityDescriptor capability(McpSkillRegistry.RuntimeState s) { return s.capabilities().get(0); }
                    RuntimeManifest.Binding binding(McpSkillRegistry.RuntimeState s) { return s.bindings().get(0); }
                    Object tools(McpSkillRegistry r) { return r.requestTools("llm", java.util.List.of(), ""); }
                }
                """);
        var registry = com.autovoice.server.skillmcp.McpSkillRegistry.class;
        var paths = new ArrayList<String>();
        for (var type : List.of(registry, com.autovoice.server.contracts.SessionContext.class,
                com.autovoice.server.contracts.tools.FunctionTool.class,
                com.autovoice.server.contracts.skill.RuntimeManifest.class))
            paths.add(Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        int result = javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-classpath", String.join(java.io.File.pathSeparator, paths), source.toString());
        assertTrue(result == 0, "[ARCH-GUARD-S20] Remediation: publish immutable registry data on the API classpath.");
        var dependencies = new java.io.StringWriter();
        var output = new java.io.PrintWriter(dependencies);
        int exit = java.util.spi.ToolProvider.findFirst("jdeps").orElseThrow().run(output, output,
                "--api-only", "-verbose:class", "-filter:none", paths.getFirst());
        assertTrue(exit == 0, dependencies.toString());
        for (String line : dependencies.toString().lines().toList()) {
            if (!line.stripLeading().startsWith("com.autovoice.server.skillmcp.") || !line.contains(" -> ")) continue;
            String type = line.split(" -> ", 2)[1].stripLeading();
            assertTrue(type.startsWith("java.") || type.startsWith("com.autovoice.server.contracts.")
                    || type.startsWith("com.autovoice.server.skillmcp."),
                    "[ARCH-GUARD-S20] " + line + " Remediation: expose only declared API types.");
        }
        for (var member : registry.getConstructors()) {
            assertTrue(!member.toGenericString().contains(".businesscatalog."),
                    "[ARCH-GUARD-S20] Remediation: inject capabilities through the tool contract.");
        }
    }

    @Test
    void contractsExposeNoJacksonSignaturesAndContainNoProviderQuotes() throws Exception {
        var exposed = new TreeSet<String>();
        var policy = new TreeSet<String>();
        for (var type : serverClasses) {
            String pkg = type.getPackageName();
            if (!pkg.startsWith("com.autovoice.server.contracts.") && !pkg.equals("com.autovoice.server.contracts")
                    && !pkg.equals("com.autovoice.server.businesscatalog.speech")) continue;
            if (pkg.startsWith("com.autovoice.server.contracts.invite") || pkg.endsWith(".testing")) continue;
            if (type.getConstructorCallsFromSelf().stream().anyMatch(call ->
                    call.getTargetOwner().getName().endsWith("CostLedger$Quote"))) policy.add(type.getName());
            var clazz = type.reflect();
            if (!java.lang.reflect.Modifier.isPublic(clazz.getModifiers())) continue;
            Stream.of(java.util.Arrays.stream(clazz.getDeclaredMethods()),
                      java.util.Arrays.stream(clazz.getDeclaredFields()),
                      java.util.Arrays.stream(clazz.getDeclaredConstructors()))
                    .flatMap(stream -> stream)
                    .filter(member -> java.lang.reflect.Modifier.isPublic(member.getModifiers())
                            || java.lang.reflect.Modifier.isProtected(member.getModifiers()))
                    .map(member -> member instanceof java.lang.reflect.Executable e
                            ? e.toGenericString() : ((java.lang.reflect.Field) member).toGenericString())
                    .filter(signature -> signature.contains("com.fasterxml.jackson.")).forEach(exposed::add);
        }
        assertTrue(exposed.isEmpty(), "[ARCH-GUARD-S18] Remediation: bind codecs at the application edge. " + exposed);
        assertTrue(policy.isEmpty(), "[ARCH-GUARD-S19] Remediation: price provider calls in contracts-invite. " + policy);
    }

    @Test void actionAuthorizationBelongsToBusinessCatalog() throws IOException {
        var violations = new ArrayList<String>();
        for (var module : List.of("llm", "speech-classic", "speech-qwen-omni", "gateway")) {
            try (var files = Files.walk(repoRoot.resolve("AutoVoiceServer/" + module + "/src/main/java"))) {
                for (var file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                    var source = Files.readString(file);
                    if (source.contains("businesscatalog.WindowCommand")) violations.add(file.getFileName() + ": parser");
                    if (Pattern.compile("\"[^\"\n]*(车窗|开窗|关窗)").matcher(source).find())
                        violations.add(file.getFileName() + ": prompt");
                }
            }
        }
        assertTrue(violations.isEmpty(), "Use per-turn ActionPolicy for tools, replies and prompts. " + violations);
        noClasses().that().resideInAnyPackage("..llm..", "..speechclassic..", "..speechqwenomni..", "..gateway..")
                .should().dependOnClassesThat().haveFullyQualifiedName("com.autovoice.server.businesscatalog.WindowCommand")
                .check(serverClasses);
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static JavaClasses serverClasses;
    private static Path repoRoot;

    @BeforeAll
    static void importProductionClasses() throws IOException {
        repoRoot = locateRepoRoot();
        serverClasses = productionClasses(System.getProperties());
    }

    // The app test classpath deliberately excludes the independent Boot applications.
    // Read every main compiler output together so edges across modules are also resolved.
    private static JavaClasses productionClasses(Properties outputs) throws IOException {
        var modules = JSON.readTree(repoRoot.resolve("shared/architecture/module-graph.json").toFile())
                .at("/server/modules");
        var paths = new ArrayList<Path>();
        for (var module : modules.properties()) {
            String name = module.getKey().substring(1);
            String classes = outputs.getProperty("server.api." + name, "");
            String extra = outputs.getProperty("server.extra." + name);
            if (extra != null) classes += java.io.File.pathSeparator + extra;
            for (String path : classes.split(java.io.File.pathSeparator, -1)) {
                assertTrue(!path.isBlank() && Files.isDirectory(Path.of(path)),
                        "[ARCH-GUARD-S27] Missing production output for " + module.getKey() + " " + path);
                paths.add(Path.of(path));
            }
        }
        var classes = new ClassFileImporter().importPaths(paths);
        assertTrue(!classes.isEmpty(), "[ARCH-GUARD-S27] No server production classes imported");
        return classes;
    }

    @Test
    void productionPackagesAreAcyclic() {
        verifyPackageCycles(serverClasses);
    }

    private static void verifyPackageCycles(JavaClasses classes) {
        slices().matching("(**)")
                .should().beFreeOfCycles()
                .because("[ARCH-GUARD-S27] Remediation: keep package dependencies one-way, including subpackages.")
                .check(classes);
    }

    @Test
    void independentApplicationsCannotHideProductionPackageCycles(@org.junit.jupiter.api.io.TempDir Path dir)
            throws IOException {
        var outputs = new Properties(System.getProperties());
        for (String module : List.of("skill-manager", "tts-server")) {
            var out = Files.createDirectory(dir.resolve(module));
            String pkg = "com.autovoice.server." + module.replace("-", "");
            var revision = Files.writeString(out.resolve("Revision.java"), """
                    package %1$s.revision;
                    import %1$s.report.Report;
                    public record Revision(long id) {
                        public Report asReport() { return new Report(this); }
                    }
                    """.formatted(pkg));
            var report = Files.writeString(out.resolve("Report.java"), """
                    package %1$s.report;
                    import %1$s.revision.Revision;
                    public record Report(Revision revision) {}
                    """.formatted(pkg));
            assertTrue(javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                    "-proc:none", "-d", out.toString(), revision.toString(), report.toString()) == 0);
            // Exercise both the regular Java output and additional main class directories.
            outputs.setProperty((module.equals("skill-manager") ? "server.api." : "server.extra.") + module,
                    out.toString());
        }
        var classes = productionClasses(outputs);
        var error = org.junit.jupiter.api.Assertions.assertThrows(AssertionError.class, () -> verifyPackageCycles(classes));
        assertTrue(error.getMessage().contains("S27") && error.getMessage().contains("skillmanager.revision")
                && error.getMessage().contains("ttsserver.revision"), error::getMessage);
    }

    @Test
    void genericModulesNeverDependOnNavigationImplementationPackages() {
        noClasses()
                .that().resideInAnyPackage(
                        "com.autovoice.server.contracts..",
                        "com.autovoice.server.agentloop..",
                        "com.autovoice.server.session..",
                        "com.autovoice.server.arbitration..",
                        "com.autovoice.server.llm..",
                        "com.autovoice.server.speechqwenomni..",
                        "com.autovoice.server.skillmcp.."
                )
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.autovoice.server.navigation..",
                        "com.autovoice.server.navigationmodel..",
                        "com.autovoice.server.navigationcap.."
                )
                .because("[ARCH-GUARD-S10] Generic modules must remain navigation-agnostic. " +
                        "Remediation: inject navigation capabilities from :app composition root via ToolCapability SPI.")
                .check(serverClasses);
    }

    @Test
    void domainAndEngineModulesNeverDependOnSpringWebOrJdbc() {
        for (String module : List.of("contracts", "agentloop", "session", "arbitration", "navigation",
                "navigationmodel", "navigationcap", "climate", "businessdialogue", "skillmcp", "llm",
                "speechclassic", "speechqwenomni")) {
            assertTrue(serverClasses.stream().anyMatch(c -> c.getPackageName().equals("com.autovoice.server." + module)),
                    "No production classes imported for " + module);
        }
        noClasses()
                .that().resideInAnyPackage(
                        "com.autovoice.server.contracts..",
                        "com.autovoice.server.agentloop..",
                        "com.autovoice.server.session..",
                        "com.autovoice.server.arbitration..",
                        "com.autovoice.server.navigation..",
                        "com.autovoice.server.navigationmodel..",
                        "com.autovoice.server.navigationcap..",
                        "com.autovoice.server.climate..",
                        "com.autovoice.server.businessdialogue..",
                        "com.autovoice.server.skillmcp..",
                        "com.autovoice.server.llm..",
                        "com.autovoice.server.speechclassic..",
                        "com.autovoice.server.speechqwenomni.."
                )
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework.web..",
                        "java.sql.."
                )
                .because("[ARCH-GUARD-S11] Domain and engine modules must not couple to Spring MVC or JDBC. " +
                        "Remediation: keep controllers in :app/:telemetry/:skill-manager and SQLite access in dedicated Store classes.")
                .check(serverClasses);
    }

    @Test
    void skillMcpCodeContainsNoVendorRoutingStringLiteralsIgnoringComments() throws IOException {
        Pattern stringLiteral = Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"");
        Pattern vendor = Pattern.compile("amap|maps_geo|maps_text_search|resolve_navigation|navigationcap", Pattern.CASE_INSENSITIVE);
        Path skillMcpSrc = repoRoot.resolve("AutoVoiceServer/skill-mcp/src/main/java");
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(skillMcpSrc)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String stripped = stripJavaComments(Files.readString(file));
                Matcher matcher = stringLiteral.matcher(stripped);
                while (matcher.find()) {
                    if (vendor.matcher(matcher.group(1)).find()) {
                        violations.add(repoRoot.relativize(file) + " -> \"" + matcher.group(1) + "\"");
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(),
                "[ARCH-GUARD-S12] Vendor/navigation routing literal found in generic :skill-mcp code (comments are ignored): " +
                        violations + ". Remediation: register capability policies in :app instead of hardcoding in :skill-mcp.");
    }

    @Test
    void wireRecordsCannotReintroduceRoutingAndProviderPolicies() throws IOException {
        Path core = repoRoot.resolve("AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts");
        String candidate = stripJavaComments(Files.readString(core.resolve("SemanticCandidate.java")));
        String context = stripJavaComments(Files.readString(core.resolve("TurnContext.java"))
                + Files.readString(core.resolve("RequestMemory.java")));
        assertTrue(!Pattern.compile("\"(navigation|stop_navigation|climate|window|conversation)\"")
                        .matcher(candidate).find(),
                "[ARCH-GUARD-S14] Remediation: validate provider and action policy in SemanticPolicy.");
        assertTrue(!Pattern.compile("\\b(appendMessages|Pattern|ROUTE_REFERENCE|CLIMATE_REFERENCE|navigation|navigationActive|waypointCount|Climate|climate|driverCelsius|draftRevision|navigation_edit_v1)\\b").matcher(context).find(),
                "[ARCH-GUARD-S14] Remediation: keep prompt and utterance rules outside TurnContext.");
        noClasses().that().resideInAPackage("com.autovoice.server.contracts..")
                .and().areRecords()
                .should().dependOnClassesThat().resideInAPackage("java.util.concurrent.atomic..")
                .because("[ARCH-GUARD-S14] Remediation: own mutable state in the runtime module.")
                .check(serverClasses);
    }

    @Test void navigationFacadeDelegatesMappingAndSelection() {
        var classes = new ClassFileImporter().importPath(Path.of(System.getProperty("server.api.capability-navigation")));
        noClasses().that().haveSimpleName("NavigationToolFacade").should().dependOnClassesThat()
                .resideInAPackage("com.fasterxml.jackson..")
                .because("[ARCH-GUARD-S23] Remediation: keep wire parsing in navigation adapters.")
                .check(classes);
        noClasses().that().haveSimpleName("NavigationToolPayloadMapper").should().dependOnClassesThat()
                .haveNameMatching(".*[.](NavigationPoiGateway|NavigationStopResolver|StageGate|HubAccessPoints)")
                .because("[ARCH-GUARD-S23] Remediation: perform supplier calls in the candidate policy.")
                .check(classes);
        noClasses().that().haveNameMatching(".*[.](NavigationResolution|NavigationCandidatePolicy|NavigationToolFacade)")
                .should().callMethodWhere(new com.tngtech.archunit.base.DescribedPredicate<com.tngtech.archunit.core.domain.JavaMethodCall>("assemble response JSON") {
                    @Override public boolean test(com.tngtech.archunit.core.domain.JavaMethodCall call) {
                        return call.getTargetOwner().getName().startsWith("com.fasterxml.jackson.databind.node.")
                                && call.getName().matches("(put|set|add).*");
                    }
                }).because("[ARCH-GUARD-S23] Remediation: use NavigationToolPayloadMapper.")
                .check(classes);
    }

    @Test
    void contractsModuleConcreteClassesAreFrozenAgainstBloat() throws IOException {
        JsonNode freeze = JSON.readTree(repoRoot.resolve("shared/architecture/contracts-freeze.json").toFile());
        int maxTotal = freeze.path("maxTotalContractsTypes").asInt();
        assertTrue(maxTotal > 0 && maxTotal <= 16 && freeze.path("allowedConcreteContractClasses").isEmpty(),
                "[ARCH-GUARD-S14] No concrete implementation exemptions are permitted in :contracts.");

        int maxNamed = freeze.path("maxNamedContractsTypes").asInt();
        assertTrue(maxNamed > 0 && maxNamed <= 30, "[ARCH-GUARD-S13] Freeze all named types, including nested contracts.");
        int maxClasses = freeze.path("maxContractClassFiles").asInt();
        assertTrue(maxClasses >= maxNamed && maxClasses <= 30, "[ARCH-GUARD-S13] Physical type budget");
        Path output = Path.of(System.getProperty("server.api.contracts"));
        verifyContracts(output, maxTotal, maxNamed, maxClasses);
        var core = new ClassFileImporter().importPath(output);
        assertTrue(core.stream().noneMatch(JavaClass::isAnonymousClass), "No anonymous core implementations");
        var dialogue = Path.of(System.getProperty("server.api.contracts-dialogue"));
        verifyContracts(dialogue, 6, 31, 32, Set.of("com.autovoice.server.contracts.dialogue"), core);
        verifyContracts(Path.of(System.getProperty("server.api.contracts-tools")), 4, 13, 13,
                Set.of("com.autovoice.server.contracts.tools"), core);
        verifyContracts(Path.of(System.getProperty("server.api.contracts-asr")), 4, 4, 5,
                Set.of("com.autovoice.server.contracts.asr"), core);
        String speech = "com.autovoice.server.businesscatalog.speech";
        Path speechOutput = Path.of(System.getProperty("server.api.business-catalog"), speech.replace('.', '/'));
        verifyContracts(speechOutput, 9, 13, 15, Set.of(speech), new ClassFileImporter().importPaths(output, dialogue));
    }

    /** A final reference is not necessarily a constant. Check retained state, not method locals. */
    private static boolean retainsState(com.tngtech.archunit.core.domain.JavaField field, Set<String> values) {
        var modifiers = field.getModifiers();
        if (!modifiers.contains(com.tngtech.archunit.core.domain.JavaModifier.FINAL)) return true;
        if (modifiers.contains(com.tngtech.archunit.core.domain.JavaModifier.SYNTHETIC)) return false;
        var type = field.getRawType();
        String name = type.getName();
        boolean component = field.getOwner().isRecord()
                && !modifiers.contains(com.tngtech.archunit.core.domain.JavaModifier.STATIC);
        // A record's Object component can be a protocol scalar. Reject mutable initializers
        // even when the declared field type hides the concrete implementation.
        if (field.getOwner().getConstructorCallsFromSelf().stream().anyMatch(call ->
                Set.of("<init>", "<clinit>").contains(call.getOrigin().getName())
                && call.getTargetOwner().getName().startsWith("java.util.concurrent.atomic."))) return true;
        if (type.isArray()) return !component || !type.getComponentType().isPrimitive();
        if (type.isPrimitive() || values.contains(name)
                || Set.of("java.lang.String", "java.lang.Boolean", "java.lang.Byte", "java.lang.Short",
                        "java.lang.Integer", "java.lang.Long", "java.lang.Float", "java.lang.Double",
                        "java.lang.Character").contains(name)) return false;
        if (component && Set.of("java.util.List", "java.util.Set", "java.util.Map", "java.lang.Object")
                .contains(name)) return false; // ContractCollections verifies each actual write.
        if (type.isInterface() && type.equals(field.getOwner())) return false; // stateless SPI constants
        // Only the actual request lease may retain its release callback and executing port.
        if (field.getOwner().isEquivalentTo(com.autovoice.server.contracts.tools.ToolExecutor.ToolProvider.Request.class)
                && (type.isEquivalentTo(com.autovoice.server.contracts.tools.ToolExecutor.class)
                    || type.isEquivalentTo(Runnable.class))) return false;
        if (field.getOwner().isEquivalentTo(com.autovoice.server.contracts.tools.ToolCallTrace.Scoped.class)
                && (type.isEquivalentTo(com.autovoice.server.contracts.StageGate.class)
                    || type.isEquivalentTo(com.autovoice.server.contracts.tools.ToolCallTrace.class))) return false;
        if (type.isEquivalentTo(com.autovoice.server.contracts.SemanticCandidate.Result.class)
                || type.isEquivalentTo(com.autovoice.server.contracts.dialogue.DialogueProposal.Directive.class)) return false;
        return true;
    }

    private static void verifyContracts(Path output, int maxTotal) {
        verifyContracts(output, maxTotal, 35, 35);
    }

    private static void verifyContracts(Path output, int maxTotal, int maxNamed, int maxClasses) {
        verifyContracts(output, maxTotal, maxNamed, maxClasses, Set.of("com.autovoice.server.contracts",
                "com.autovoice.server.contracts.telemetry"), List.of());
    }

    private static void verifyContracts(Path output, int maxTotal, int maxNamed, int maxClasses,
            Set<String> packages, Iterable<JavaClass> dependencies) {
        var contracts = new ClassFileImporter().importPath(output);
        try (var files = Files.walk(output)) {
            long count = files.filter(f -> f.toString().endsWith(".class")).count();
            assertTrue(count == contracts.size() && count <= maxClasses,
                    "[ARCH-GUARD-S13] physical class files " + count + ", imported " + contracts.size()
                    + ", budget " + maxClasses + ". Count every nested, local and anonymous implementation.");
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        var topLevelContracts = contracts.stream().filter(JavaClass::isTopLevelClass).toList();
        for (var type : contracts) {
            assertTrue(packages.contains(type.getPackageName()),
                    "[ARCH-GUARD-S13] Move foreign package out of :contracts: " + type.getName());
        }
        assertTrue(!topLevelContracts.isEmpty(),
                "[ARCH-GUARD-S13] ArchUnit imported 0 classes from com.autovoice.server.contracts");
        assertTrue(topLevelContracts.size() <= maxTotal,
                "[ARCH-GUARD-S13] :contracts top-level type count (" + topLevelContracts.size() +
                        ") exceeded freeze limit (" + maxTotal + "). " +
                        "Remediation: place new domain/business contracts in a dedicated domain contract module instead of :contracts.");

        long named = contracts.stream().filter(type -> !type.isAnonymousClass()).count();
        assertTrue(named <= maxNamed, "[ARCH-GUARD-S13] :contracts named type count " + named
                + " exceeds " + maxNamed + ". Remediation: move domain types to their owning module.");
        Set<String> values = contracts.stream().filter(type -> type.isRecord() || type.isEnum())
                .map(JavaClass::getName).collect(java.util.stream.Collectors.toSet());
        for (var type : dependencies) if (type.isRecord() || type.isEnum()) values.add(type.getName());
        ContractCollections.verify(output, values);
        List<String> unexpectedConcrete = new ArrayList<>();
        for (JavaClass clazz : contracts) {
            // Local anonymous callbacks can only capture final compiler-generated fields.
            boolean isPureContract = (clazz.isAnonymousClass() && clazz.getFields().stream().allMatch(field ->
                    field.getModifiers().contains(com.tngtech.archunit.core.domain.JavaModifier.SYNTHETIC)
                    && field.getModifiers().contains(com.tngtech.archunit.core.domain.JavaModifier.FINAL)))
                    || (clazz.isInterface() && !clazz.isAnnotation())
                    || clazz.isEnum()
                    || clazz.isRecord()
                    || clazz.isAssignableTo(Exception.class);
            boolean mutable = clazz.getFields().stream().anyMatch(field -> retainsState(field, values));
            if (!isPureContract || mutable) {
                unexpectedConcrete.add(clazz.getName());
            }
        }
        assertTrue(unexpectedConcrete.isEmpty(),
                "[ARCH-GUARD-S14] New concrete implementation class(es) added to :contracts: " + unexpectedConcrete +
                        ". Remediation: :contracts only accepts interfaces, records, enums, or exceptions. " +
                        "Move concrete logic/catalogs out of :contracts (never add to contracts-freeze.json).");
    }

    @Test void nestedAndAnonymousContractsConsumeTheBudget(@org.junit.jupiter.api.io.TempDir Path root) throws Exception {
        for (String kind : List.of("named", "anonymous")) {
            var dir = Files.createDirectory(root.resolve(kind));
            var file = dir.resolve("Probe.java");
            var source = new StringBuilder("package com.autovoice.server.contracts; public interface Probe {");
            for (int i = 0; i < 35; i++) {
                source.append(kind.equals("named") ? "interface Nested" + i + " {}"
                        : "Probe callback" + i + " = new Probe() {};");
            }
            Files.writeString(file, source.append("}").toString());
            assertTrue(javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                    "-proc:none", "-d", dir.toString(), file.toString()) == 0);
            var failure = org.junit.jupiter.api.Assertions.assertThrows(AssertionError.class,
                    () -> verifyContracts(dir, 35));
            assertTrue(failure.getMessage().contains("S13"), failure.getMessage());
        }
    }

    @Test void freezeRejectsForeignAndNestedImplementations(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        for (String pkg : List.of("com.autovoice.server.contractprobe", "com.autovoice.server.contracts")) {
            var root = Files.createDirectory(dir.resolve(pkg));
            var file = root.resolve("Probe.java");
            Files.writeString(file, "package " + pkg + "; public interface Probe { class State { int mutable; } }");
            assertTrue(javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                    "-proc:none", "-d", root.toString(), file.toString()) == 0);
            var error = org.junit.jupiter.api.Assertions.assertThrows(AssertionError.class, () -> verifyContracts(root, 35));
            assertTrue(error.getMessage().contains(pkg.endsWith("probe") ? "S13" : "S14"));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "other = Map.of();",
            "payload = Map.copyOf(payload); other = Map.of();",
            "payload = snapshotPayload(payload); other = snapshotPayload(other);"
    })
    void telemetrySnapshotIsRequiredAndCannotAuthorizeOtherFields(String assignments,
            @org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        var file = dir.resolve("TelemetryEvent.java");
        Files.writeString(file, """
                package com.autovoice.server.contracts.telemetry;
                import java.util.Map;
                public record TelemetryEvent(Map<String,Object> payload, Map<String,Object> other) {
                    public TelemetryEvent { %s }
                    private static Map<String,Object> snapshotPayload(Map<String,Object> source) { return Map.of(); }
                }
                """.formatted(assignments));
        assertTrue(javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", dir.toString(), file.toString()) == 0);
        var error = org.junit.jupiter.api.Assertions.assertThrows(AssertionError.class,
                () -> ContractCollections.verify(dir, Set.of()));
        assertTrue(error.getMessage().contains("S14") && error.getMessage().contains(
                assignments.contains("snapshotPayload") ? "TelemetryEvent.other" : "TelemetryEvent.payload"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "@interface ExtraMetadata {}",
            "class ErrorState extends Error {}",
            "enum Policy { ONE; final java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger(); int nextDecision(){return n.incrementAndGet();} }",
            "java.util.concurrent.atomic.AtomicBoolean flag = new java.util.concurrent.atomic.AtomicBoolean();",
            "enum Policy { ONE; final java.util.List<String> cache = new java.util.ArrayList<>(); }",
            "int[] counter = {0};",
            "record Bytes(byte[] counter) {}",
            "record A(java.util.Date t) {}",
            "interface Handle {} record A(java.util.List<Handle> t){public A { t=java.util.List.copyOf(t); }}",
            "record A(byte[] t){public A {t=t.clone();} public byte[] t(){return t.clone();} void edit(){t[0]=1;}}",
            "record A(Object t) {}",
            "record A(java.util.List<String> t) {}",
            "enum A { INSTANCE; private final java.util.Random r = new java.util.Random(); public int next(){return r.nextInt();} }",
            "record A(byte[] t){public A {t.clone();} public byte[] t(){t.clone(); return t;}}",
            "record A(byte[] t){public A {t=t.clone();} public byte[] t(){t.clone(); return t;}}",
            "record A(byte[] t){public A {t.clone();} public byte[] t(){return t.clone();}}",
            "record A(byte[] t){public A {t=t.clone();} public byte[] t(){return t.clone();} Object leak(){return t;}}",
            "record State(java.util.Map<String,Integer> values) {}",
            "record State(java.util.Set<String> values) { public State { java.util.Set.copyOf(values); } }",
            "record State(java.util.List<String> a, java.util.List<String> b) { public State { a = java.util.List.copyOf(a); } }",
            "record State(java.util.List<java.util.Map<String,String>> a) { public State { a = java.util.List.copyOf(a); } }",
            "record State(java.util.List<String> a) { public State { a = java.util.List.copyOf(a); } void mutate(){var b=a; b.clear();} }",
            "record State(java.util.List<String> a) { public State { a = java.util.Collections.unmodifiableList(a); } }",
            "record Bytes(byte[] counter) { public Bytes { counter = counter.clone(); } }",
            "enum Policy { ONE; final Object state = new java.util.concurrent.atomic.AtomicInteger(); }",
            "record State(java.util.concurrent.atomic.AtomicLong count) {}"
    })
    void freezeRejectsMutableFinalState(String field, @org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        var file = dir.resolve("Probe.java");
        Files.writeString(file, "package com.autovoice.server.contracts; public interface Probe { " + field + " }");
        assertTrue(javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", dir.toString(), file.toString()) == 0);
        var error = org.junit.jupiter.api.Assertions.assertThrows(AssertionError.class, () -> verifyContracts(dir, 35));
        assertTrue(error.getMessage().contains("S14"));
    }

    @Test void releasePersistenceCannotConstructOrReachOrchestration() {
        var classes = new ClassFileImporter().importPath(Path.of(System.getProperty("server.api.skill-manager")));
        var writers = new HashSet<String>();
        var stores = new HashSet<String>();
        for (var type : classes) {
            if (type.getSimpleName().endsWith("Store")) {
                stores.add(type.getSimpleName());
                checkPersistence(type, new HashSet<>());
            }
            for (var call : type.getMethodCallsFromSelf()) {
                if (call.getTargetOwner().getSimpleName().equals("SkillPlatformReleaseStore")
                        && call.getTarget().getName().equals("createRelease"))
                    writers.add(type.getSimpleName());
            }
        }
        assertTrue(stores.containsAll(Set.of("SkillPlatformStore", "SkillPlatformReleaseStore")));
        assertTrue(writers.equals(Set.of("ReleaseWriter")), "[ARCH-GUARD-S16] " + writers
                + " Remediation: keep connection pins and release insertion in ReleaseWriter.");
    }

    // Constructor/field injection alone misses local new expressions and helper factories.
    private static void checkPersistence(JavaClass source, Set<JavaClass> visited) {
        if (!visited.add(source)) return;
        for (var edge : source.getDirectDependenciesFromSelf()) {
            var target = edge.getTargetClass();
            if (!target.getPackageName().equals(source.getPackageName())) continue;
            assertTrue(!Set.of("PlatformManifests", "ConnectionPinWriter", "ReleaseWriter", "ReleaseQueries",
                    "ReleaseProjection", "ReleaseTransitions", "SkillPlatformService", "SkillPlatformReleaseCoordinator",
                    "RuntimePlatformFeed", "PublishedConnections").contains(target.getSimpleName()),
                    () -> "[ARCH-GUARD-S16] " + edge.getDescription()
                            + " Remediation: compose release policy outside persistence, including method bodies.");
            checkPersistence(target, visited);
        }
    }

    @Test void releaseQueriesCannotIssueCommands() {
        Path path = Path.of(System.getProperty("server.api.skill-manager"));
        var classes = new ClassFileImporter().importPath(path);
        var reads = Set.of("ManifestCodec", "ReleaseQueries", "ReleaseEvidence", "ReleaseBuildEvidence",
                "ReleaseCommandEvidence", "RuntimePlatformFeed", "ReleaseTransitions", "PublishedConnections",
                "ReleaseObservation", "ReleaseReadView", "ReleaseSnapshots", "SnapshotView");
        var seen = new HashSet<String>();
        for (var type : classes) {
            for (var call : type.getMethodCallsFromSelf()) {
                String owner = call.getTargetOwner().getSimpleName();
                String method = call.getTarget().getName();
                if (owner.equals("ReleaseTransitions") && method.equals("inspectPending")) {
                    assertTrue(Set.of("ReleaseTransitions.pending", "ReleaseQueries.latest", "ReleaseProjection.repairDesired")
                            .contains(type.getSimpleName() + "." + call.getOrigin().getName()),
                            "[ARCH-GUARD-S25] " + call.getDescription()
                                    + " Remediation: require the committed projection via pending before advancing.");
                }
                if (owner.equals("ReleaseProjection") && Set.of("activate", "repairDesired").contains(method)) {
                    assertTrue(type.getSimpleName().equals("SkillPlatformReleaseCoordinator")
                            && (call.getOrigin().getName().contains("retryReleaseLocked")
                            || (method.equals("activate") && call.getOrigin().getName().contains("refreshReceiptsLocked"))),
                            "[ARCH-GUARD-S25] " + call.getDescription()
                                    + " Remediation: only explicit retry can repair a projection.");
                }
            }
            if (!reads.contains(type.getSimpleName())) continue;
            seen.add(type.getSimpleName());
            boolean adapter = type.getName().equals("com.autovoice.server.skillmanager.ReleaseSnapshots$SnapshotView");
            var storeReads = switch (type.getName()) {
                case "com.autovoice.server.skillmanager.ReleaseSnapshots" ->
                        Set.of("SkillPlatformStore.legacy", "SqliteSkillStore.transaction");
                case "com.autovoice.server.skillmanager.ReleaseSnapshots$SnapshotView" ->
                        Set.of("SqliteSkillStore.requireTransaction", "SkillPlatformStore.legacy",
                                "SkillPlatformStore.release", "SkillPlatformStore.releases",
                                "SkillPlatformStore.latestReleaseSeq", "SkillPlatformStore.releaseWatermark",
                                "SkillPlatformStore.setting", "SkillPlatformStore.connectionRevision",
                                "SkillPlatformStore.revocationWatermarks");
                default -> Set.<String>of();
            };
            for (var call : type.getMethodCallsFromSelf()) {
                String owner = call.getTargetOwner().getSimpleName();
                String method = call.getTarget().getName();
                boolean forbidden = Set.of("ReleaseProjection", "ReleaseWriter", "ConnectionPinWriter",
                        "SkillPlatformReleaseCoordinator", "SkillWebhookNotifier", "SkillPlatformService",
                        "RuntimeManifestClient").contains(owner)
                        || ("PlatformManifests".equals(owner) && !(adapter && Set.of("activeManifest",
                        "manifestForHash", "migrationAllowed", "promptForManifest", "publishedPrompt").contains(method)))
                        || call.getTargetOwner().getPackageName().equals("java.sql")
                        || (owner.endsWith("Store") && !storeReads.contains(owner + "." + method));
                assertTrue(!forbidden, () -> "[ARCH-GUARD-S24] " + call.getDescription()
                        + " Remediation: keep release reads free of commands and projection writes.");
            }
        }
        assertTrue(seen.equals(reads), "Missing read-side production bytecode: " + seen);
    }

    @Test
    void safetyEvaluationCannotBorrowGatewayPackageAccess() throws IOException {
        Path eval = repoRoot.resolve("AutoVoiceServer/content-safety/eval");
        Pattern gateway = Pattern.compile("(?m)^\\s*package\\s+com\\.autovoice\\.server\\.gateway\\s*;");
        try (var files = Files.walk(eval)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                assertTrue(!gateway.matcher(stripJavaComments(Files.readString(file))).find(),
                        "[ARCH-GUARD-S15] " + file + " Remediation: put gateway probes in :gateway test sources.");
            }
        }
    }

    @Test
    void noUnexpectedSplitPackagesAcrossServerModules() throws IOException {
        JsonNode freeze = JSON.readTree(repoRoot.resolve("shared/architecture/contracts-freeze.json").toFile());
        Set<String> allowedSplit = new HashSet<>();
        freeze.path("allowedServerSplitPackages").forEach(n -> allowedSplit.add(n.asText()));

        Map<String, Set<String>> packageToModules = new HashMap<>();
        Map<Path, String> owners = new HashMap<>();
        for (String root : List.of("AutoVoiceServer", "shared")) {
            try (var modules = Files.list(repoRoot.resolve(root))) {
                for (Path module : modules.filter(Files::isDirectory).toList()) {
                    Path src = module.resolve("src");
                    if (!Files.isDirectory(src)) continue;
                    try (var sources = Files.walk(src)) {
                        // Include test, testFixtures and variants, but not Java samples under resources.
                        sources.filter(f -> f.toString().endsWith(".java"))
                                .filter(f -> src.relativize(f).getNameCount() >= 3)
                                .filter(f -> Set.of("java", "kotlin").contains(src.relativize(f).getName(1).toString()))
                                .forEach(f -> owners.put(f.toAbsolutePath().normalize(), root + ":" + module.getFileName()));
                    }
                }
            }
        }
        var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(null, null, java.nio.charset.StandardCharsets.UTF_8)) {
            var task = (com.sun.source.util.JavacTask) compiler.getTask(null, files, null,
                    List.of("-proc:none"), null, files.getJavaFileObjectsFromPaths(owners.keySet()));
            for (var unit : task.parse()) {
                var file = Path.of(unit.getSourceFile().toUri()).normalize();
                var name = unit.getPackageName();
                assertTrue(name != null, "[ARCH-GUARD-S15] Remediation: declare a package in " + file);
                packageToModules.computeIfAbsent(name.toString(), k -> new TreeSet<>()).add(owners.get(file));
            }
        }
        assertTrue(packageToModules.containsKey("com.autovoice.safety")
                        && packageToModules.containsKey("com.autovoice.server.contracts"),
                "[ARCH-GUARD-S15] Remediation: inspect both shared and server sources.");

        List<String> violations = new ArrayList<>();
        for (Map.Entry<String, Set<String>> entry : packageToModules.entrySet()) {
            if (entry.getValue().size() > 1 && !allowedSplit.contains(entry.getKey())) {
                violations.add(entry.getKey() + " -> " + entry.getValue());
            }
        }
        assertTrue(violations.isEmpty(),
                "[ARCH-GUARD-S15] Unexpected split package(s) across AutoVoiceServer modules: " + violations +
                        ". Remediation: give each Gradle module a unique Java package namespace.");
    }

    private static String stripJavaComments(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int i = 0;
        while (i < source.length()) {
            char c = source.charAt(i);
            char next = i + 1 < source.length() ? source.charAt(i + 1) : '\0';
            if (c == '"') {
                out.append(c);
                i++;
                while (i < source.length()) {
                    char ch = source.charAt(i);
                    out.append(ch);
                    if (ch == '\\' && i + 1 < source.length()) {
                        out.append(source.charAt(i + 1));
                        i += 2;
                        continue;
                    }
                    i++;
                    if (ch == '"') break;
                }
                continue;
            }
            if (c == '/' && next == '/') {
                i += 2;
                while (i < source.length() && source.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && next == '*') {
                i += 2;
                while (i + 1 < source.length() && !(source.charAt(i) == '*' && source.charAt(i + 1) == '/')) i++;
                i += 2;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    static Path locateRepoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 6 && dir != null; depth++, dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("shared/architecture/contracts-freeze.json"))) {
                return dir;
            }
        }
        throw new IllegalStateException("Cannot locate repository root containing shared/architecture/contracts-freeze.json from " + Path.of("").toAbsolutePath());
    }

    @Test void auditFreezeRejectsStatefulRecord(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        var file=dir.resolve("Probe.java");
        Files.writeString(file,"""
          package com.autovoice.server.contracts;
          public interface Probe {
              record Policy(java.util.List<Integer> state) {
                  public int nextDecision(){state.add(1);return state.size();}
              }
          }
          """);
        assertTrue(javax.tools.ToolProvider.getSystemJavaCompiler().run(null,null,null,
                "-proc:none","-d",dir.toString(),file.toString())==0);
        org.junit.jupiter.api.Assertions.assertThrows(AssertionError.class,()->verifyContracts(dir,35));
    }
}
