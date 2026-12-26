plugins { `java-library` }
java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
dependencies {
    implementation(libs.jackson.databind)
    api(project(":contracts"))
    testImplementation(libs.junit)
}
tasks.test { useJUnitPlatform() }
sourceSets.main { resources { srcDir("../../shared/contracts"); include("climate-actions.schema.json") } }
sourceSets.test { resources.srcDir("../../shared/fixtures") }
