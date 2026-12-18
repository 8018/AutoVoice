plugins { `java-library` }
java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
dependencies {
    implementation(project(":content-safety"))
    api(project(":contracts"))
    testImplementation(libs.junit)
}
tasks.test { useJUnitPlatform() }
sourceSets.test { resources.srcDir("../../shared/fixtures") }
