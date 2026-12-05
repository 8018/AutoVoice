plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin { jvmToolchain(21) }

dependencies {
    api(project(":voice-core"))
    testImplementation(libs.junit)
}

tasks.test { useJUnitPlatform() }
