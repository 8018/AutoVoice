plugins { `java-library` }
java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
dependencies {
    implementation(libs.jackson.databind)
    api(project(":contracts"))
    testImplementation(libs.junit)
}
tasks.test { useJUnitPlatform() }
apply(from = rootProject.file("../shared/resource-bundles.gradle"))
