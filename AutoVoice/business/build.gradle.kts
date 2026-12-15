plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":navigation-domain"))
    implementation(project(":voice-core"))
    implementation(project(":common"))
    api(project(":business:api"))
    implementation(libs.gson)
    testImplementation(libs.junit)
}

tasks.test { useJUnitPlatform() }

sourceSets.test { resources.srcDir("../../shared/fixtures") }
