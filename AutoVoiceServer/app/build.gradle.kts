plugins {
    `java`
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dependency.management)
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencies {
    implementation(project(":business-catalog"))
    implementation(project(":contracts-invite"))
    implementation(libs.sqlite.jdbc)
    implementation(project(":content-safety"))
    implementation(project(":contracts"))
    implementation(project(":contracts-asr"))
    implementation(project(":contracts-dialogue"))
    implementation(project(":contracts-tools"))
    implementation(project(":contracts-skill"))
    implementation(project(":agent-loop"))
    implementation(project(":session"))
    implementation(project(":tts-gateway"))
    implementation(project(":gateway"))
    implementation(project(":nlu-gateway"))
    implementation(project(":navigation-domain"))
    implementation(project(":navigation-model"))
    implementation(project(":business-dialogue"))
    implementation(project(":telemetry"))
    implementation(project(":skill-mcp"))
    implementation(project(":capability-navigation"))
    implementation(project(":llm"))
    implementation(project(":asr-gateway"))
    implementation(libs.spring.boot.starter.web)
    implementation(libs.spring.boot.starter.websocket)
    implementation(libs.okhttp)
    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.archunit.junit5)
    testImplementation("org.ow2.asm:asm-commons:9.7.1")
    testImplementation("org.ow2.asm:asm-analysis:9.7.1")
    testImplementation(testFixtures(project(":contracts")))
    testImplementation(testFixtures(project(":capability-navigation")))
    testImplementation(testFixtures(project(":telemetry")))
    testImplementation(testFixtures(project(":gateway")))
    testImplementation(testFixtures(project(":tts-gateway")))
    testImplementation(libs.okhttp)
    testImplementation(libs.mockwebserver)
    implementation(project(":speech-classic"))
    implementation(project(":speech-qwen-omni"))
}

// A detached consumer per library, outside Spring dependency management and app dependencies.
// Pass a file per configuration to avoid Windows command-line limits.
val consumerPaths = layout.buildDirectory.dir("architecture/consumers")
val resolveConsumerPaths = tasks.register("resolveConsumerPaths") {
    outputs.dir(consumerPaths)
}
rootProject.subprojects.forEach { producer ->
    producer.pluginManager.withPlugin("java-library") {
        val dependency = rootProject.dependencies.project(mapOf("path" to producer.path))
        if (producer.name == "contracts-skill") {
            val runtime = rootProject.configurations.detachedConfiguration(dependency).apply {
                attributes {
                    attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
                    attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
                    attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
                }
            }
            resolveConsumerPaths.configure {
                inputs.files(runtime).withPropertyName("skill-runtime").withPathSensitivity(PathSensitivity.ABSOLUTE)
                doLast { consumerPaths.get().file("skill.runtime").asFile.writeText(runtime.asPath) }
            }
            tasks.test { inputs.files(runtime).withPropertyName("skill-runtime").withNormalizer(ClasspathNormalizer::class) }
        }
        val cp = rootProject.configurations.detachedConfiguration(dependency).apply {
            attributes {
                attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_API))
                attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
                attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
            }
        }
        resolveConsumerPaths.configure {
            inputs.files(cp).withPropertyName("consumer-${producer.name}").withPathSensitivity(PathSensitivity.ABSOLUTE)
            doLast {
                consumerPaths.get().file("${producer.name}.cp").asFile.writeText(cp.asPath)
            }
        }
        tasks.test {
            inputs.files(cp).withPropertyName("api-jars-${producer.name}").withNormalizer(ClasspathNormalizer::class)
        }
    }
}

tasks.test {
    dependsOn(resolveConsumerPaths)
    inputs.dir(consumerPaths)
    systemProperty("server.consumers", consumerPaths.get().asFile.absolutePath)
    useJUnitPlatform()
    // Inspect production bytecode without adding any sibling to the application's classpath.
    rootProject.subprojects.forEach { module ->
        val classes = module.tasks.named<JavaCompile>("compileJava").flatMap { it.destinationDirectory }
        val extra = module.extensions.getByType<SourceSetContainer>()["main"].output.classesDirs - files(classes)
        inputs.dir(classes).withPropertyName("api-${module.name}").withPathSensitivity(PathSensitivity.RELATIVE)
        inputs.files(extra).withPropertyName("extra-${module.name}").withPathSensitivity(PathSensitivity.RELATIVE)
        doFirst {
            systemProperty("server.api.${module.name}", classes.get().asFile.absolutePath)
            if (!extra.isEmpty) systemProperty("server.extra.${module.name}", extra.asPath)
        }
    }
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    mainClass.set("com.autovoice.server.app.AutoVoiceServerApplication")
}

// Compare the actual HTTP payload against the resolver schema captured before extraction.
apply(from = rootProject.file("../shared/resource-bundles.gradle"))
val stageQaFixtures by tasks.registering(Sync::class) {
    into(layout.buildDirectory.dir("generated/qaFixtures"))
    from(project(":capability-navigation").file("src/test/resources/navigation-facade-golden.json"))
    from(rootProject.file("../docs/qa/skill-platform-v2/umbrella-cases.json"))
}
sourceSets.test { resources.srcDir(stageQaFixtures) }
