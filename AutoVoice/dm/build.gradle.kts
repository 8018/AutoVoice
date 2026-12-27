import groovy.json.JsonSlurper

plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin { jvmToolchain(21) }

dependencies {
    api(project(":voice-core"))
    api(project(":engine:api"))
    api(project(":business:api"))
    api(project(":tts:api"))
    api(libs.coroutines.core)
    testImplementation("org.ow2.asm:asm:9.7.1")
    testImplementation("org.ow2.asm:asm-analysis:9.7.1")
    testImplementation("org.ow2.asm:asm-tree:9.7.1")
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}

val mainClasses = sourceSets.main.get().output.classesDirs
tasks.test {
    useJUnitPlatform()
    val catalog = rootProject.file("../shared/contracts/operations.json")
    inputs.file(catalog)
    val operations = (JsonSlurper().parse(catalog) as Map<*, *>)["operations"] as List<*>
    val domains = operations.map { (it as Map<*, *>)["domain"] as String }.toSortedSet()
    systemProperty("dm.taskDomains", domains.joinToString(","))
    inputs.files(mainClasses)
    systemProperty("dm.mainClasses", mainClasses.asPath)
}

// Inspect production outputs only. No implementation is added to the DM test classpath.
val transportModules = listOf(
    ":voice-core", ":common:api", ":engine:api", ":business:api", ":tts:api",
    ":engine:local-command-rules", ":dm", ":engine", ":business", ":tts",
)
for (module in transportModules) {
    val owner = if (module == path) project else evaluationDependsOn(module)
    val outputs = owner.extensions.getByType<SourceSetContainer>().getByName("main").output.classesDirs
    tasks.test {
        inputs.files(outputs)
        systemProperty("transport.$module", outputs.asPath)
    }
}
tasks.test { systemProperty("transport.modules", transportModules.joinToString(",")) }
