plugins {
    `java-library`
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencies {
    api(project(":business-catalog"))
    implementation(project(":contracts-invite"))
    api(project(":contracts"))
    api(project(":contracts-asr"))
    api(project(":contracts-dialogue"))
    api(project(":contracts-tools"))
    implementation(project(":speech-classic"))
    api(project(":agent-loop"))
    testImplementation(project(":navigation-model"))
    implementation(libs.okhttp)
    implementation(libs.jackson.databind)
    implementation(libs.slf4j.api)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
}

tasks.test {
    useJUnitPlatform()
}
