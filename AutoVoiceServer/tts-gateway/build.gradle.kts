plugins {
    `java-library`
    `java-test-fixtures`
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencies {
    implementation(project(":contracts-invite"))
    // TtsProvider/Reply 是公开 API 的一部分（implements TtsProvider、返回 Reply）
    api(project(":contracts"))
    api(project(":contracts-dialogue"))
    implementation(libs.okhttp)
    testFixturesImplementation(libs.okhttp)
    implementation(libs.jackson.databind)
    implementation(libs.slf4j.api)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
}

tasks.test {
    useJUnitPlatform()
}
