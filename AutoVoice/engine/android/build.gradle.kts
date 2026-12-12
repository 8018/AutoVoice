plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.autovoice.voiceengine.android"
    compileSdk = 34
    defaultConfig { minSdk = 26 }
    flavorDimensions += "speechChannel"
    productFlavors {
        create("iflytek") { dimension = "speechChannel" }
        create("open") { dimension = "speechChannel"; minSdk = 27 }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    testOptions {
        unitTests.all { it.useJUnitPlatform() }
        unitTests.isReturnDefaultValues = true
    }
    buildTypes.getByName("debug") { enableUnitTestCoverage = true }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21) } }

dependencies {
    api(project(":engine:api"))
    implementation(project(":engine"))
    implementation(project(":engine:channels"))
    implementation(project(":common"))
    implementation(libs.coroutines.core)
    implementation(libs.okhttp)
    testImplementation(libs.junit)
    testImplementation(project(":dm"))
    testImplementation(project(":business"))
    testImplementation(project(":tts"))
    testImplementation(libs.mockwebserver)
    testImplementation(libs.orgjson)
    testImplementation(libs.coroutines.test)
}
