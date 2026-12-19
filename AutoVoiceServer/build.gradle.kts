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

val verifyServerModuleBoundaries by tasks.registering {
    group = "verification"
    description = "Enforce server module dependency boundaries (contracts/agent-loop/session/arbitration remain domain-agnostic)."
    doLast {
        fun projectDeps(modulePath: String): Set<String> {
            val sub = project(modulePath)
            val conf = sub.configurations.findByName("compileClasspath") ?: return emptySet()
            return conf.allDependencies
                .filterIsInstance<org.gradle.api.artifacts.ProjectDependency>()
                .map { it.dependencyProject.path }
                .toSet()
        }

        // Navigation decisions and evidence are plain JDK values. Reject runtime-only leaks too.
        for (name in listOf("compileClasspath", "runtimeClasspath")) {
            val domain = project(":navigation-domain").configurations.getByName(name)
            val domainGraph = domain.incoming.resolutionResult
            require(domain.allDependencies.isEmpty() && domainGraph.allDependencies.isEmpty()) {
                "Only JDK is allowed in :navigation-domain $name. Found ${domain.allDependencies.toList()}"
            }
            for (module in listOf(":llm", ":speech-qwen-omni", ":skill-mcp")) {
                val conf = project(module).configurations.getByName(name)
                val graph = conf.incoming.resolutionResult
                require(graph.allDependencies.none { it is UnresolvedDependencyResult }) { "Unresolved $module $name" }
                val forbidden = setOf(":navigation-domain", ":capability-navigation", ":navigation-model")
                val leaked = graph.allComponents.mapNotNull { (it.id as? ProjectComponentIdentifier)?.projectPath }
                    .filter { it in forbidden }
                require(leaked.isEmpty()) { "Navigation implementation in $module $name: $leaked" }
                require(conf.allDependencies.none { it is FileCollectionDependency }) { "Local library in $module $name" }
            }
        }
        require(projectDeps(":skill-mcp").all { it in setOf(":contracts", ":agent-loop") })
        // Inspect the resolved production closure. Test fixtures may use the navigation adapter.
        val genericProjects = setOf(":skill-mcp", ":contracts", ":agent-loop")
        val genericGroups = setOf(
            "com.fasterxml.jackson", "com.fasterxml.jackson.core", "com.fasterxml.jackson.dataformat",
            "com.squareup.okhttp3", "com.squareup.okio", "io.modelcontextprotocol.sdk", "org.slf4j",
            "org.jetbrains.kotlin", "org.jetbrains", "io.projectreactor", "org.reactivestreams",
            "com.networknt", "com.ethlo.time", "org.yaml",
        )
        for (name in listOf("compileClasspath", "runtimeClasspath")) {
            val graph = project(":skill-mcp").configurations.getByName(name).incoming.resolutionResult
            require(graph.allDependencies.none { it is UnresolvedDependencyResult }) { "Unresolved :skill-mcp $name" }
            val unexpected = graph.allComponents.map { it.id }.filterNot { id ->
                when (id) {
                    is ProjectComponentIdentifier -> id.projectPath in genericProjects
                    is ModuleComponentIdentifier -> id.group in genericGroups
                    else -> false
                }
            }
            require(unexpected.isEmpty()) { "Unexpected :skill-mcp $name dependencies: $unexpected" }
            for (module in genericProjects) {
                val dependencies = project(module).configurations.getByName(name).allDependencies
                require(dependencies.none { it is FileCollectionDependency }) { "Local library in $module $name" }
            }
        }
        require(projectDeps(":capability-navigation").all { it in setOf(":contracts", ":navigation-domain") })
        val vendor = Regex("amap|maps_geo|maps_text_search|resolve_navigation|navigationcap", RegexOption.IGNORE_CASE)
        fileTree("skill-mcp/src/main/java").matching { include("**/*.java") }.forEach {
            require(!vendor.containsMatchIn(it.readText())) { "Vendor routing in generic MCP module: $it" }
        }

        for (module in listOf("contracts", "agent-loop", "llm", "speech-qwen-omni", "skill-mcp")) {
            val implementation = Regex("""com\.autovoice\.server\.navigation(?:cap)?\.|resolve_navigation|NavigationTrace""")
            fileTree("$module/src/main/java").matching { include("**/*.java") }.forEach {
                require(!implementation.containsMatchIn(it.readText())) {
                    "Install capability policies in the composition root, not in $it"
                }
            }
        }

        val contractsDeps = projectDeps(":contracts")
        require(contractsDeps.isEmpty()) { ":contracts must not depend on other server modules, found: $contractsDeps" }

        val agentLoopDeps = projectDeps(":agent-loop")
        val forbiddenAgentLoop = agentLoopDeps - setOf(":contracts")
        require(forbiddenAgentLoop.isEmpty()) {
            ":agent-loop must remain domain-agnostic (only :contracts allowed), found: $forbiddenAgentLoop"
        }

        val sessionDeps = projectDeps(":session") - setOf(":contracts")
        require(sessionDeps.isEmpty()) { ":session must only depend on :contracts, found: $sessionDeps" }

        val arbitrationDeps = projectDeps(":arbitration") - setOf(":contracts")
        require(arbitrationDeps.isEmpty()) { ":arbitration must only depend on :contracts, found: $arbitrationDeps" }
    }
}
