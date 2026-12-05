plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin { jvmToolchain(21) }

dependencies {
    api(libs.coroutines.core)
    api(project(":voice-core"))
    testImplementation(libs.junit)
}

tasks.test { useJUnitPlatform() }
