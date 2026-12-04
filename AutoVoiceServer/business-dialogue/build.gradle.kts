plugins { `java-library` }
java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
dependencies {
    api(project(":contracts"))
    testImplementation(libs.junit)
}
tasks.test { useJUnitPlatform() }
sourceSets.test { resources.srcDir("../../shared/fixtures") }
