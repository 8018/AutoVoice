import groovy.json.JsonSlurper

apply(from = "resource-bundles.gradle")
apply(from = "architecture/source-ownership.gradle")

tasks.register("verifySharedBoundaries") {
    dependsOn("verifySourceOwnership")
    group = "verification"
    doLast {
        val matrix = JsonSlurper().parse(file("architecture/module-graph.json")) as Map<*, *>
        val consumers = matrix["sharedConsumers"] as Map<*, *>
        check(subprojects.map { it.path }.toSet() == consumers.keys) {
            "[ARCH-GUARD-B02] Unregistered or missing shared project. Remediation: reconcile sharedConsumers."
        }
        for (module in subprojects) {
            for (name in listOf("compileClasspath", "runtimeClasspath")) {
                val config = module.configurations.getByName(name)
                check(config.allDependencies.isEmpty() && config.incoming.resolutionResult.allDependencies.isEmpty()) {
                    "[ARCH-GUARD-B03] ${module.path} $name must be pure JDK. Remediation: remove external dependencies."
                }
            }
        }
    }
}
