plugins {
    `java-library`
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencies {
    implementation(project(":contracts-invite"))
    // TtsProvider/Reply 是公开 API 的一部分（implements TtsProvider、返回 Reply）
    api(project(":contracts"))
    implementation(libs.okhttp)
    implementation(libs.jackson.databind)
    implementation(libs.slf4j.api)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
}

tasks.test {
    useJUnitPlatform()
}
