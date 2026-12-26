plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":navigation-domain"))
    implementation(project(":voice-core"))
    implementation(project(":common:api"))
    api(project(":business:api"))
    implementation(libs.gson)
    testImplementation(project(":common"))
    testImplementation(libs.junit)
    testImplementation("org.ow2.asm:asm:9.7.1")
    testImplementation(libs.mockwebserver)
    testImplementation(libs.coroutines.test)
    testImplementation(project(":tts"))
}

tasks.test { useJUnitPlatform() }

apply(from = rootProject.file("../shared/resource-bundles.gradle"))
