plugins {
    `java-library`
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencies {
    implementation(project(":business-catalog"))
    api(project(":contracts"))
    api(project(":contracts-tools"))
    implementation(libs.jackson.databind)
    testImplementation(libs.junit)
}

tasks.test {
    useJUnitPlatform()
}
