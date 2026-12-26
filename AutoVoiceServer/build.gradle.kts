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

subprojects {
    pluginManager.withPlugin("java") {
        apply(plugin = "jacoco")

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
        val matrixFile = rootProject.file("../shared/architecture/module-graph.json")
        require(matrixFile.isFile) { "[ARCH-GUARD-S00] Missing module matrix: ${matrixFile.absolutePath}" }
        @Suppress("UNCHECKED_CAST")
        val rootJson = JsonSlurper().parse(matrixFile) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val serverSection = rootJson["server"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val modules = serverSection["modules"] as Map<String, Map<String, Any?>>

        val sharedConsumers = rootJson["sharedConsumers"] as Map<*, *>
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

        for ((modulePath, spec) in modules) {
            val sub = project(modulePath)
            @Suppress("UNCHECKED_CAST")
            val allowedProjects = (spec["allowedProjects"] as? List<String> ?: emptyList()).toSet()
            @Suppress("UNCHECKED_CAST")
            val allowedExternalGroups = (spec["allowedExternalGroups"] as? List<String>)?.toSet()
            val pureJdk = (spec["pureJdk"] as? Boolean) ?: false
            val rejectLocalLibraries = (spec["rejectLocalLibraries"] as? Boolean) ?: false

            if (modulePath == ":skill-mcp") {
                check(sub.configurations.getByName("compileClasspath").allDependencies.none { it.name == "business-catalog" }) {
                    "[ARCH-GUARD-S20] Remediation: depend on the tool SPI in :contracts."
                }
            }
            // A clean signature alone does not prevent a transitive SDK on a consumer's compile classpath.
            for (name in listOf("api", "compileOnlyApi", "apiElements")) {
                val exported = sub.configurations.findByName(name)?.allDependencies ?: continue
                val unexpected = exported.filterNot { dep ->
                    when (dep) {
                        is org.gradle.api.artifacts.ProjectDependency -> when (dep.dependencyProject.path) {
                            ":contracts" -> true
                            ":contracts-skill" -> modulePath == ":skill-mcp"
                            ":agent-loop" -> modulePath in setOf(":llm", ":navigation-model")
                            ":navigation-domain" -> modulePath == ":navigation-model"
                            else -> false
                        }
                        else -> dep.group == "com.autovoice.shared" &&
                            (modulePath == ":gateway" && dep.name == "navigation-wire" ||
                                modulePath == ":content-safety" && dep.name == "content-safety")
                    }
                }
                check(unexpected.isEmpty()) {
                    "[ARCH-GUARD-S17] $modulePath exports $unexpected via $name. " +
                        "Remediation: expose only SPI dependencies and keep SDK implementations internal."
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
