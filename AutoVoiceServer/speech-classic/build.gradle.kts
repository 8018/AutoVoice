plugins {
    `java-library`
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencies {
    implementation(libs.jackson.annotations)
    api(project(":business-catalog"))
    implementation(project(":contracts-invite"))
    implementation(project(":content-safety"))
    api(project(":contracts"))
    api(project(":contracts-asr"))
    api(project(":contracts-dialogue"))
    testImplementation(libs.junit)
}

tasks.test {
    useJUnitPlatform()
}
