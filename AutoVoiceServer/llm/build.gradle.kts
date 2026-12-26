plugins {
    `java-library`
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencies {
    implementation(project(":business-catalog"))
    implementation(project(":contracts-invite"))
    implementation(project(":content-safety"))
    // LlmProvider/Reply/SessionContext 是公开 API 的一部分（implements LlmProvider、返回 CompletableFuture<Reply>）
    api(project(":contracts"))
    api(project(":contracts-dialogue"))
    api(project(":contracts-tools"))
    api(project(":agent-loop"))
    testImplementation(project(":navigation-model"))
    testImplementation(libs.okhttp)
    implementation(libs.jackson.databind)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
}

apply(from = rootProject.file("../shared/resource-bundles.gradle"))

tasks.test {
    useJUnitPlatform()
    val live = providers.environmentVariable("SAFETY_LOCAL_MODELS").orElse("0")
    inputs.property("liveModels", live)
    val deepSeek = providers.environmentVariable("SAFETY_DEEPSEEK_LIVE").orElse("0")
    inputs.property("liveDeepSeek", deepSeek)
    outputs.upToDateWhen { live.get() != "1" && deepSeek.get() != "1" }
}
