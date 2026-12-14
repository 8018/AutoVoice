import org.gradle.api.tasks.testing.Test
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

        require(projectDeps(":skill-mcp").all { it in setOf(":contracts", ":agent-loop") })
        require(projectDeps(":capability-navigation").all { it in setOf(":contracts", ":navigation-domain") })
        val vendor = Regex("amap|maps_geo|maps_text_search|resolve_navigation|navigationcap", RegexOption.IGNORE_CASE)
        fileTree("skill-mcp/src/main/java").matching { include("**/*.java") }.forEach {
            require(!vendor.containsMatchIn(it.readText())) { "Vendor routing in generic MCP module: $it" }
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
