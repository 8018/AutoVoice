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
    testImplementation(libs.junit)
}


tasks.test {
    useJUnitPlatform()
}
