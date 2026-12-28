plugins { `java-library` }
java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
dependencies {
    implementation(libs.jackson.databind)
    implementation(project(":business-catalog"))
    api(project(":contracts"))
    implementation(project(":climate-domain"))
    testImplementation(libs.junit)
}
tasks.test { useJUnitPlatform() }
apply(from = rootProject.file("../shared/resource-bundles.gradle"))
