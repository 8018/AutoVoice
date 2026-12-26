plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api("com.autovoice.shared:content-safety:1.0.0")
    implementation(libs.gson)
    implementation(libs.coroutines.core)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}

apply(from = rootProject.file("../shared/resource-bundles.gradle"))

tasks.test {
    useJUnitPlatform()
}
