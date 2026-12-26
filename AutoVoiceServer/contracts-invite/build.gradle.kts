plugins {
    `java-library`
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencies {
    api(project(":contracts"))
    api(libs.jackson.databind)
    testImplementation(libs.junit)
}

tasks.test {
    useJUnitPlatform()
}
