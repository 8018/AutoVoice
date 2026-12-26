plugins { `java-library` }
java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
dependencies {
    implementation(libs.jackson.annotations)
    testImplementation(libs.jackson.databind)
    implementation(project(":content-safety"))
    api(project(":contracts"))
    api(project(":contracts-dialogue"))
    testImplementation(libs.junit)
}
tasks.test { useJUnitPlatform() }
apply(from = rootProject.file("../shared/resource-bundles.gradle"))
