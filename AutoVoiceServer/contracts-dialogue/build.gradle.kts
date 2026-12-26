plugins { `java-library` }

java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }

dependencies {
    api(project(":contracts"))
    testImplementation(libs.junit)
    implementation(libs.jackson.databind)
    testImplementation(libs.jackson.datatype.jsr310)
}

tasks.test { useJUnitPlatform() }
apply(from = rootProject.file("../shared/resource-bundles.gradle"))
