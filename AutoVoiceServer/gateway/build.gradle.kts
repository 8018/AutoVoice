plugins {
    `java-test-fixtures`
    `java-library`
    alias(libs.plugins.spring.dependency.management)
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencyManagement {
    imports {
        mavenBom("org.springframework.boot:spring-boot-dependencies:${libs.versions.springBoot.get()}")
    }
}

dependencies {
    testFixturesImplementation("org.springframework:spring-test")
    implementation(libs.jackson.databind)
    api(project(":business-catalog"))
    api(project(":contracts-invite"))
    implementation(project(":content-safety"))
    api("com.autovoice.shared:navigation-wire:1.0.0")
    implementation("com.atlassian.commonmark:commonmark:0.13.0")
    api(project(":contracts"))
    api(project(":contracts-dialogue"))
    testImplementation(project(":contracts-asr"))
    api(project(":arbitration"))
    api(project(":session"))
    api(project(":nlu-gateway"))
    // VoiceGatewayHandler implements WebSocketHandler. Keep Boot, servlet and JSON stacks private.
    api("org.springframework:spring-websocket:6.1.13")
    implementation(libs.spring.boot.starter.websocket)
    implementation(libs.spring.boot.starter.json)
    testImplementation(libs.junit)
    testImplementation(testFixtures(project(":contracts")))
    testImplementation(testFixtures(project(":tts-gateway")))
    testImplementation(libs.mockwebserver)
    testImplementation(project(":tts-gateway"))
    testImplementation(project(":business-dialogue"))
    testImplementation(project(":speech-classic"))
    testImplementation(project(":speech-qwen-omni"))
}

sourceSets.test {
    resources.srcDir("../../shared/fixtures")
    resources.srcDir("../../shared/contracts")
}

tasks.test {
    useJUnitPlatform()
    // AC-TEST-2: the protocol conformance test records real handler downlink frames here so
    // shared/validate-protocol-conformance.mjs can validate them without a running server.
    systemProperty("autovoice.protocol.recordDir",
        providers.gradleProperty("protocolRecordDir")
            .orElse(layout.buildDirectory.dir("protocol-recordings").map { it.asFile.absolutePath })
            .get())
}

// Keep the probe beside its package-private interceptor and out of production jars.
tasks.register<JavaExec>("documentTiming") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.autovoice.server.gateway.DocumentTiming")
    maxHeapSize = "192m"
}
