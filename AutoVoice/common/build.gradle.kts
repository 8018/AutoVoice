plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(project(":common:api"))
    implementation("com.nimbusds:nimbus-jose-jwt:10.6")
    implementation(libs.okhttp)
    implementation(libs.retrofit)
    implementation(libs.retrofit.gson)
    implementation(libs.coroutines.core)
    implementation(libs.gson)
    testRuntimeOnly("org.xerial:sqlite-jdbc:3.45.3.0")
    testImplementation(libs.orgjson)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}

sourceSets.main { java.srcDir("../../shared/navigation-wire/src/main/java") }
sourceSets.test { resources.srcDir("../../shared/fixtures") }

tasks.test {
    useJUnitPlatform()
}
