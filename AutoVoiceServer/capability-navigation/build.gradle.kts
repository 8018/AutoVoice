plugins {
    `java-test-fixtures`
    `java-library`
    alias(libs.plugins.spring.dependency.management)
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencyManagement {
    imports {
        mavenBom("org.springframework.boot:spring-boot-dependencies:${libs.versions.springBoot.get()}")
    }
}

dependencies {
    testFixturesImplementation(libs.okhttp)
    testFixturesImplementation(libs.jackson.databind)
    api(project(":business-catalog"))
    implementation(project(":contracts-invite"))
    api(project(":contracts"))
    api(project(":contracts-tools"))
    api(project(":navigation-domain"))
    implementation(libs.okhttp)
    implementation(libs.jackson.databind)
    implementation(libs.slf4j.api)

    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
}

tasks.test {
    useJUnitPlatform()
}
