plugins {
    `java-library`
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencies {
    implementation(libs.jackson.annotations)
    implementation(project(":business-catalog"))
    implementation(project(":contracts-invite"))
    implementation(project(":content-safety"))
    api(project(":contracts"))
    testImplementation(libs.junit)
}

tasks.test {
    useJUnitPlatform()
}
