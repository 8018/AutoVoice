plugins {
    `java-test-fixtures`
    `java`
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dependency.management)
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencies {
    testFixturesImplementation(project(":contracts-invite"))
    implementation(project(":contracts-invite"))
    implementation(project(":contracts"))
    implementation(libs.spring.boot.starter.web)
    implementation(libs.sqlite.jdbc)
    testImplementation(libs.spring.boot.starter.test)
    testImplementation(testFixtures(project(":contracts")))
}

sourceSets.main {
    resources.srcDir(layout.buildDirectory.dir("generated-web-resources"))
}

val verifyTelemetryWebAssets by tasks.registering {
    group = "verification"
    description = "Verify telemetry-web Vite bundle exists when packaging with -PrequireWebAssets=true."
    doLast {
        if (providers.gradleProperty("requireWebAssets").orNull == "true") {
            val indexHtml = layout.buildDirectory.file("generated-web-resources/static/telemetry/index.html").get().asFile
            require(indexHtml.isFile) {
                "[ARCH-GUARD-W01] Missing built telemetry-web bundle at ${indexHtml.absolutePath}. " +
                    "Remediation: run 'npm --prefix AutoVoiceServer/telemetry-web run build' before packaging."
            }
        }
    }
}

tasks.named("processResources") {
    dependsOn(verifyTelemetryWebAssets)
}

tasks.test {
    useJUnitPlatform()
    // The gated G4 run materializes 100k turns / 1.5M raw events in-process; the
    // default 512m test worker heap spends the run in GC instead of exercising SQLite.
    if (System.getenv("VOICE_QUALITY_LOAD") == "1") {
        maxHeapSize = "2g"
    }
}
