plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":voice-core"))
    api(project(":business:api"))
    implementation(libs.gson)
    testImplementation(libs.junit)
}

tasks.test { useJUnitPlatform() }
