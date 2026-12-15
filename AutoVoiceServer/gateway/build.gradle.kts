plugins {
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
    implementation("com.atlassian.commonmark:commonmark:0.13.0")
    api(project(":contracts"))
    implementation(project(":arbitration"))
    implementation(project(":session"))
    implementation(project(":nlu-gateway"))
    implementation(libs.spring.boot.starter.websocket)
    implementation(libs.spring.boot.starter.json)
    testImplementation(libs.junit)
    testImplementation(testFixtures(project(":contracts")))
    testImplementation(libs.mockwebserver)
    testImplementation(project(":navigation-domain"))
    testImplementation(project(":speech-classic"))
}

sourceSets.main { java.srcDir("../../shared/navigation-wire/src/main/java") }
sourceSets.test {
    resources.srcDir("../../shared/fixtures")
    resources.srcDir("../../shared/contracts")
}

tasks.test {
    useJUnitPlatform()
}
