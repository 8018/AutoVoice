plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin { jvmToolchain(21) }

dependencies {
    api(project(":engine:api"))
    implementation(project(":voice-core"))
    implementation(project(":engine:local-command-rules"))
    implementation(project(":gateway-client"))
    implementation(project(":message-dispatch"))
    implementation(libs.coroutines.core)
    implementation(libs.gson)
    testImplementation(libs.junit)
}

tasks.test { useJUnitPlatform() }
