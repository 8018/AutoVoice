plugins { `java-library` }
java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
dependencies {
    api(project(":contracts"))
    implementation(project(":climate-domain"))
    testImplementation(libs.junit)
}
tasks.test { useJUnitPlatform() }
