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
    testImplementation(testFixtures(project(":contracts")))
    testImplementation(libs.okhttp)
    testImplementation(libs.mockwebserver)
    implementation(project(":speech-classic"))
    implementation(project(":speech-qwen-omni"))
}

tasks.test {
    useJUnitPlatform()
    // Inspect production bytecode without adding any sibling to the application's classpath.
    rootProject.subprojects.forEach { module ->
        val classes = module.layout.buildDirectory.dir("classes/java/main")
        dependsOn("${module.path}:compileJava")
        inputs.dir(classes).withPropertyName("api-${module.name}").withPathSensitivity(PathSensitivity.RELATIVE)
        systemProperty("server.api.${module.name}", classes.get().asFile.absolutePath)
    }
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    mainClass.set("com.autovoice.server.app.AutoVoiceServerApplication")
}

// Compare the actual HTTP payload against the resolver schema captured before extraction.
tasks.processTestResources {
    from(rootProject.file("../shared/fixtures/navigation/baseline.json")) { into("navigation") }
    from(project(":capability-navigation").file("src/test/resources/navigation-facade-golden.json"))
    from(rootProject.file("../docs/qa/skill-platform-v2/umbrella-cases.json"))
}
