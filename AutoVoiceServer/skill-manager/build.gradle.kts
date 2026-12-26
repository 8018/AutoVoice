plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }

dependencies {
    implementation(project(":business-catalog"))
    implementation(project(":contracts-invite"))
    implementation(project(":content-safety"))
    implementation(project(":contracts"))
    implementation(project(":contracts-dialogue"))
    implementation(project(":contracts-tools"))
    implementation(project(":contracts-skill"))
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

sourceSets.main {
    resources.srcDir(layout.buildDirectory.dir("generated-web-resources"))
}

val verifySkillManagerWebAssets by tasks.registering {
    group = "verification"
    description = "Verify skill-manager-web Vite bundle exists when packaging with -PrequireWebAssets=true."
    doLast {
        if (providers.gradleProperty("requireWebAssets").orNull == "true") {
            val indexHtml = layout.buildDirectory.file("generated-web-resources/static/skill-manager/index.html").get().asFile
            require(indexHtml.isFile) {
                "[ARCH-GUARD-W02] Missing built skill-manager-web bundle at ${indexHtml.absolutePath}. " +
                    "Remediation: run 'npm --prefix AutoVoiceServer/skill-manager-web run build' before packaging."
            }
        }
    }
}

tasks.named("processResources") {
    dependsOn(verifySkillManagerWebAssets)
}

tasks.test { useJUnitPlatform() }

tasks.bootJar { mainClass.set("com.autovoice.server.skillmanager.SkillManagerApplication") }
