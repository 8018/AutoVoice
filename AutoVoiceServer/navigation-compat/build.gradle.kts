plugins {
    `java-library`
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencies {
    api(project(":contracts"))
    api(project(":navigation-domain"))
    api(project(":agent-loop"))
    implementation(project(":capability-navigation"))
    implementation(libs.jackson.databind)
    testImplementation(testFixtures(project(":navigation-domain")))
    testImplementation(libs.junit)
}

sourceSets.test { resources.srcDir("../../shared/fixtures") }

tasks.test {
    useJUnitPlatform()
}
