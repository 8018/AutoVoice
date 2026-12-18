plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }

dependencies {
    implementation(project(":content-safety"))
    implementation(project(":contracts"))
    implementation(project(":skill-mcp"))
    implementation(project(":capability-navigation"))
    implementation(project(":llm"))
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("com.squareup.okhttp3:okhttp")
    implementation(libs.mcp.core)
    implementation(libs.mcp.json.jackson2)
    implementation("com.fasterxml.jackson.core:jackson-databind")
    implementation("org.xerial:sqlite-jdbc:3.45.3.0")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation(testFixtures(project(":contracts")))
    testImplementation(libs.mockwebserver)
}

tasks.test { useJUnitPlatform() }

tasks.bootJar { mainClass.set("com.autovoice.server.skillmanager.SkillManagerApplication") }
