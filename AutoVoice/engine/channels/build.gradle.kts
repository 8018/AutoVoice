import java.util.Properties

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

val rawLocalProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
val privateSdk = (providers.gradleProperty("privateSdkCredentials").orNull
    ?: rawLocalProps.getProperty("privateSdkCredentials", "false")) == "true"
val localProps = if (privateSdk) rawLocalProps else Properties()
fun xfyunProp(key: String): String = "\"" + localProps.getProperty(key, "").replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "com.autovoice.engine.channels"
    compileSdk = 34
    defaultConfig {
        minSdk = 26
        // 讯飞离线命令词凭据（Task 34 接线；空串时本地候选按未命中收口）
        buildConfigField("String", "XFYUN_APPID", xfyunProp("xfyun.appid"))
        buildConfigField("String", "XFYUN_API_KEY", xfyunProp("xfyun.apiKey"))
        buildConfigField("String", "XFYUN_API_SECRET", xfyunProp("xfyun.apiSecret"))
    }
    flavorDimensions += "speechChannel"
    productFlavors {
        create("iflytek") { dimension = "speechChannel" }
        create("open") {
            dimension = "speechChannel"
            minSdk = 27
        }
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildTypes.getByName("debug") { enableUnitTestCoverage = true }
    testOptions {
        unitTests.all { it.useJUnitPlatform() }
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21) }
}

dependencies {
    api(project(":voice-core"))
    api(project(":engine:audio-frontend"))
    api(libs.coroutines.core)
    implementation(project(":engine"))
    implementation(project(":engine:adapter-iflytek"))
    "iflytekImplementation"(project(":engine:audio-frontend-legacy"))
    "openImplementation"(project(":engine:adapter-firered"))
    "openImplementation"(project(":engine:adapter-webrtc"))

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    for ((channel, sdk) in mapOf("Iflytek" to "AIKit", "Open" to "AIKit-wake")) {
        if (providers.gradleProperty("useIflytekStub").orNull == "true" ||
            !rootProject.file("engine/adapter-iflytek/libs/$sdk.aar").isFile) {
            add("test${channel}RuntimeOnly", project(":engine:iflytek-sdk-stub"))
        }
    }
}
