plugins { `java-library` }

java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }

dependencies {
    implementation(libs.jackson.databind)
    api("com.autovoice.shared:content-safety:1.0.0")
    api(project(":contracts"))
    implementation(libs.okhttp)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.junit)
}

val stageQaFixtures by tasks.registering(Sync::class) {
    into(layout.buildDirectory.dir("generated/qaFixtures"))
    from("../../docs/qa") {
        include("navigation-acceptance-corpus.json", "weather-skill-cases.json")
    }
}
sourceSets.test { resources.srcDir(stageQaFixtures) }

tasks.test {
    useJUnitPlatform()
    val external = providers.environmentVariable("SAFETY_CORPUS").isPresent
    inputs.property("externalSafetyCorpus", external)
    outputs.upToDateWhen { !external }
}
