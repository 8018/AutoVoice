plugins { `java-library` }

java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
sourceSets.main { java.srcDir("../../shared/content-safety") }

dependencies {
    api(project(":contracts"))
    implementation(libs.okhttp)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.junit)
}

tasks.processTestResources {
    from("../../docs/qa") {
        include("navigation-acceptance-corpus.json", "weather-skill-cases.json")
    }
}

tasks.test {
    useJUnitPlatform()
    val external = providers.environmentVariable("SAFETY_CORPUS").isPresent
    inputs.property("externalSafetyCorpus", external)
    outputs.upToDateWhen { !external }
}
