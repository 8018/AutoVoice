import groovy.json.JsonSlurper
import org.gradle.api.tasks.testing.Test
import org.gradle.api.artifacts.FileCollectionDependency
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    alias(libs.plugins.spring.boot) apply false
    alias(libs.plugins.spring.dependency.management) apply false
}

val moduleGraph by lazy {
    val file = rootProject.file("../shared/architecture/module-graph.json")
    require(file.isFile) { "[ARCH-GUARD-S00] Missing module matrix: ${file.absolutePath}" }
    JsonSlurper().parse(file) as Map<*, *>
}
val serverModules by lazy {
    @Suppress("UNCHECKED_CAST")
    (moduleGraph["server"] as Map<*, *>)["modules"] as Map<String, Map<String, Any?>>
}

// Keep test dependencies isolated. A new JavaCompile task is production by default.
fun Project.productionCompilers() = tasks.withType<JavaCompile>().matching {
    it.name != "compileTestJava" && it.name != "compileTestFixturesJava"
}

// Task-level files and javac options need not appear in any dependency configuration.
fun verifyJdkOnly(task: JavaCompile) {
    val options = task.options
    val files = task.classpath.files + options.annotationProcessorPath?.files.orEmpty() +
        options.bootstrapClasspath?.files.orEmpty() + options.sourcepath?.files.orEmpty()
    val pathOptions = setOf("-cp", "-classpath", "--class-path", "-p", "--module-path",
        "--upgrade-module-path", "--patch-module", "-processorpath", "--processor-path",
        "--processor-module-path", "-sourcepath", "--source-path", "--module-source-path", "-bootclasspath")
    val extra = options.allCompilerArgs.filter {
        it.substringBefore('=') in pathOptions || it.startsWith("-Xbootclasspath") || it.startsWith("@")
    }
    check(files.isEmpty() && extra.isEmpty()) {
        "[ARCH-GUARD-S05] ${task.path} has non-JDK compiler inputs: $files $extra. " +
            "Remediation: remove external class, processor and source paths from the pure JDK module."
    }
}

subprojects {
    pluginManager.withPlugin("java") {
        apply(plugin = "jacoco")

        if (serverModules[path]?.get("pureJdk") == true) {
            productionCompilers().configureEach {
                // Run after doFirst actions added by individual modules, immediately before javac.
                doFirst { verifyJdkOnly(this as JavaCompile) }
            }
        }

        tasks.withType<Test>().configureEach {
            finalizedBy(tasks.named("jacocoTestReport"))
            if (project.path == ":app") {
                // NavigationWireReplayTest and app backend wiring depend on AUTOVOICE_SPEECH_BACKEND
                // and write frames outside the build directory when NAV_REPLAY_DIR is set.
                inputs.property(
                    "autovoiceSpeechBackend",
                    providers.environmentVariable("AUTOVOICE_SPEECH_BACKEND").orElse(""),
                )
                outputs.doNotCacheIf("Navigation replay frames are written outside the build directory") {
                    providers.environmentVariable("NAV_REPLAY_DIR").isPresent
                }
            }
        }
        tasks.named<JacocoReport>("jacocoTestReport") {
            dependsOn(tasks.withType<Test>())
            reports {
                xml.required.set(true)
                html.required.set(true)
            }
        }
    }
}

apply(from = "../shared/architecture/source-ownership.gradle")

val verifyServerModuleBoundaries by tasks.registering {
    dependsOn("verifySourceOwnership")
    dependsOn(gradle.includedBuild("shared").task(":verifySharedBoundaries"))
    group = "verification"
    description = "Enforce default-deny server module dependency matrix declared in shared/architecture/module-graph.json across full compile and runtime closures."
    doLast {
        val modules = serverModules
        val sharedConsumers = moduleGraph["sharedConsumers"] as Map<*, *>
        val actualSubprojects = subprojects.map { it.path }.toSet()
        val unregistered = (actualSubprojects - modules.keys).sorted()
        require(unregistered.isEmpty()) {
            "[ARCH-GUARD-S01] Unregistered server subproject(s): $unregistered. " +
                "Remediation: register each module and its allowedProjects in shared/architecture/module-graph.json."
        }
        val stale = (modules.keys - actualSubprojects).sorted()
        require(stale.isEmpty()) {
            "[ARCH-GUARD-S02] Stale server module(s) in shared/architecture/module-graph.json: $stale."
        }

        val splitContracts = setOf(":contracts-asr", ":contracts-dialogue", ":contracts-tools")
        for ((modulePath, spec) in modules) {
            val sub = project(modulePath)
            @Suppress("UNCHECKED_CAST")
            val allowedProjects = (spec["allowedProjects"] as? List<String> ?: emptyList()).toSet()
            @Suppress("UNCHECKED_CAST")
            val allowedExternalGroups = (spec["allowedExternalGroups"] as? List<String>)?.toSet()
            val pureJdk = (spec["pureJdk"] as? Boolean) ?: false
            val rejectLocalLibraries = (spec["rejectLocalLibraries"] as? Boolean) ?: false
            if (pureJdk) sub.productionCompilers().forEach(::verifyJdkOnly)

            if (modulePath == ":skill-mcp") {
                check(sub.configurations.getByName("compileClasspath").allDependencies.none { it.name == "business-catalog" }) {
                    "[ARCH-GUARD-S20] Remediation: depend on the tool SPI in :contracts."
                }
            }
            // S21 bounds the signatures. S17 requires their exact exported SPI set in both
            // declarations and outgoing variants. compileOnlyApi cannot smuggle an extra dependency.
            val splitPorts = modules.filterValues { spec ->
                modulePath in (spec["directConsumers"] as? List<*> ?: emptyList<String>())
            }.keys
            for (configuration in listOf("compileClasspath", "runtimeClasspath")) {
                val directPorts = sub.configurations.getByName(configuration).allDependencies
                    .filterIsInstance<org.gradle.api.artifacts.ProjectDependency>()
                    .map { it.dependencyProject.path }.filter { modules[it]?.containsKey("directConsumers") == true }.toSet()
                check(directPorts == splitPorts) {
                    "[ARCH-GUARD-S26] $modulePath $configuration declares $directPorts, expected $splitPorts. " +
                        "Remediation: do not promote a transitive contract to a direct dependency."
                }
            }
            val ports = when (modulePath) {
                ":contracts" -> setOf("com.fasterxml.jackson.core:jackson-annotations:2.17.2")
                ":llm" -> setOf(":agent-loop")
                ":skill-mcp" -> setOf(":contracts-skill")
                ":navigation-model" -> setOf(":navigation-domain", ":agent-loop")
                ":capability-navigation" -> setOf(":navigation-domain", ":business-catalog")
                ":speech-classic" -> setOf(":business-catalog")
                ":speech-qwen-omni" -> setOf(":agent-loop", ":business-catalog")
                ":gateway" -> setOf(":session", ":arbitration", ":nlu-gateway", ":business-catalog",
                    ":contracts-invite", "com.autovoice.shared:navigation-wire:1.0.0",
                    "org.springframework:spring-websocket:6.1.13")
                ":content-safety" -> setOf("com.autovoice.shared:content-safety:1.0.0")
                else -> emptySet()
            }
            // S26 declarations for other internal dependencies cannot grant new API exports.
            val required = if (sub.plugins.hasPlugin("java-library") && ":contracts" in allowedProjects)
                ports + ":contracts" + splitPorts.intersect(splitContracts) else ports
            for (name in listOf("api", "compileOnlyApi", "apiElements")) {
                val exported = sub.configurations.findByName(name)?.allDependencies ?: continue
                val actual = exported.map { dep ->
                    if (dep is org.gradle.api.artifacts.ProjectDependency) dep.dependencyProject.path
                    else "${dep.group}:${dep.name}:${dep.version}"
                }
                val expected = if (name == "compileOnlyApi") emptySet() else required
                check(actual.toSet() == expected && actual.size == expected.size) {
                    "[ARCH-GUARD-S17] $modulePath exports $actual via $name, expected $expected. " +
                        "Remediation: expose only the declared SPI dependencies and keep SDK implementations internal."
                }
            }

            for (confName in listOf("compileClasspath", "runtimeClasspath")) {
                val conf = sub.configurations.findByName(confName)
                    ?: error("[ARCH-GUARD-S03] Missing $confName in server module $modulePath.")
                val graph = conf.incoming.resolutionResult
                require(graph.allDependencies.none { it is UnresolvedDependencyResult }) {
                    "[ARCH-GUARD-S04] Unresolved dependency in $modulePath $confName."
                }
                if (pureJdk) {
                    require(conf.allDependencies.isEmpty() && graph.allDependencies.isEmpty()) {
                        "[ARCH-GUARD-S05] Only JDK is allowed in $modulePath $confName. Found: ${conf.allDependencies.toList()}"
                    }
                    continue
                }
                if (rejectLocalLibraries) {
                    require(conf.allDependencies.none { it is FileCollectionDependency }) {
                        "[ARCH-GUARD-S06] Local file library dependency is forbidden in $modulePath $confName."
                    }
                }

                for (edge in graph.allDependencies.filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()) {
                    val target = edge.selected.id as? ProjectComponentIdentifier ?: continue
                    if (target.build.isCurrentBuild) continue
                    val owner = edge.from.id as? ProjectComponentIdentifier
                    val consumers = (sharedConsumers[target.projectPath] as? Map<*, *>)?.get("server") as? List<*>
                    check(target.build.buildPath == ":shared" && owner != null && owner.build.isCurrentBuild &&
                        consumers != null && owner.projectPath in consumers) {
                        "[ARCH-GUARD-B04] Forbidden composite edge $edge. Remediation: use the registered shared adapter."
                    }
                }
                val resolvedProjects = graph.allComponents
                    .mapNotNull { (it.id as? ProjectComponentIdentifier)?.takeIf { id -> id.build.isCurrentBuild }?.projectPath }
                    .filter { it != modulePath }
                    .toSet()
                val unexpectedProjects = (resolvedProjects - allowedProjects).sorted()
                require(unexpectedProjects.isEmpty()) {
                    "[ARCH-GUARD-S07] Server module $modulePath ($confName) depends on forbidden project(s): $unexpectedProjects " +
                        "(allowed: ${allowedProjects.sorted()}). " +
                        "Remediation: depend only on allowed SPI/domain modules and wire implementations in the composition root (:app)."
                }

                if (allowedExternalGroups != null) {
                    val unexpectedExternal = graph.allComponents
                        .mapNotNull { it.id as? ModuleComponentIdentifier }
                        .filter { it.group !in allowedExternalGroups }
                        .map { "${it.group}:${it.module}" }
                        .sorted()
                        .distinct()
                    require(unexpectedExternal.isEmpty()) {
                        "[ARCH-GUARD-S08] Generic module $modulePath ($confName) pulled unexpected external dependencies: $unexpectedExternal."
                    }
                }
            }
        }
    }
}

if (tasks.findByName("check") == null) {
    tasks.register("check") {
        group = "verification"
        dependsOn(verifyServerModuleBoundaries)
    }
} else {
    tasks.named("check").configure {
        dependsOn(verifyServerModuleBoundaries)
    }
}
subprojects {
    tasks.matching { it.name == "check" }.configureEach {
        dependsOn(verifyServerModuleBoundaries)
    }
}
