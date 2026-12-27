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
    testImplementation(libs.junit)
    testImplementation("org.ow2.asm:asm:9.7.1")
    testImplementation(libs.coroutines.test)
}

tasks.test {
    inputs.file("../../shared/fixtures/navigation-refinements.tsv")
    useJUnitPlatform()
}

apply(from = rootProject.file("../shared/resource-bundles.gradle"))
