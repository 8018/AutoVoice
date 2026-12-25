plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin { jvmToolchain(21) }

dependencies {
    api(project(":tts:api"))
    implementation(project(":common:api"))
    implementation(libs.gson)
    implementation(libs.coroutines.core)
    testImplementation(project(":common"))
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}

tasks.test { useJUnitPlatform() }
