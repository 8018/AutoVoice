plugins {
    `java-library`
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencies {
    implementation(libs.jackson.annotations)
    implementation(project(":business-catalog"))
    api(project(":contracts"))
    testImplementation(libs.junit)
    testImplementation(testFixtures(project(":contracts")))
}

tasks.test {
    useJUnitPlatform()
}
