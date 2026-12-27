plugins {
    `java-library`
    `java-test-fixtures`
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencies {
    testImplementation(libs.junit)
}

tasks.test {
    inputs.file("../../shared/fixtures/navigation-refinements.tsv")
    useJUnitPlatform()
}
