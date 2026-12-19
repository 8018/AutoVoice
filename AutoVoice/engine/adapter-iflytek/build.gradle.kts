import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.autovoice.adapteriflytek"
    compileSdk = 34

    defaultConfig {
        minSdk = 26

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    flavorDimensions += "speechChannel"
    buildFeatures { buildConfig = true }
    productFlavors {
        create("iflytek") {
            dimension = "speechChannel"
            buildConfigField("String", "AIKIT_ABILITIES", "\"e867a88f2;e75f07b62\"")
        }
        create("open") {
            dimension = "speechChannel"
            minSdk = 27
            buildConfigField("String", "AIKIT_ABILITIES", "\"e867a88f2\"")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildTypes {
        getByName("debug") {
            enableUnitTestCoverage = true
        }
    }

    testOptions {
        // 单测用 JUnit 5（与 voice-core / audio-frontend 保持一致）
        unitTests.all { it.useJUnitPlatform() }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

val channelSdk = mapOf("iflytek" to "AIKit", "open" to "AIKit-wake")
val forceStub = providers.gradleProperty("useIflytekStub").orNull == "true"

// The Kotlin compiler's classpath snapshot can otherwise reuse stub-compiled output for a real-vendor
// build (or the reverse) once org.gradle.caching is enabled. Keep the two bytecode variants apart.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    inputs.property("useIflytekStub", forceStub)
    inputs.property("hasIflytekVendorAar", file("libs/AIKit.aar").isFile)
    inputs.property("hasOpenVendorAar", file("libs/AIKit-wake.aar").isFile)
}

dependencies {
    implementation(project(":voice-core"))
    "iflytekImplementation"(project(":engine:local-command-rules"))
    for ((channel, sdk) in channelSdk) {
        val testChannel = "test" + channel.replaceFirstChar { it.uppercase() }
        if (!forceStub && file("libs/$sdk.aar").isFile) {
            add("${channel}Implementation", mapOf("name" to sdk, "ext" to "aar"))
        } else {
            add("${channel}CompileOnly", project(":engine:iflytek-sdk-stub"))
            add("${testChannel}Implementation", project(":engine:iflytek-sdk-stub"))
        }
    }
    testImplementation(libs.junit)
}

for ((channel, sdk) in channelSdk) {
    val vendorAar = file("libs/$sdk.aar")
    if (forceStub || !vendorAar.isFile) continue
    val channelName = channel.replaceFirstChar { it.uppercase() }
    val verifySdk = tasks.register("verify${channelName}VendorAar") {
        inputs.file(vendorAar)
        doLast {
            val prefix = "jni/arm64-v8a/"
            val wake = "libef7d69542_v10260_aee.so"
            val command = "libeabb2f029_v10170_aee.so"
            val expected = if (channel == "open") setOf(wake) else setOf(wake, command)
            val excludedPlugins = if (channel == "iflytek") {
                setOf("libebd1bade4_v116_aee.so", "libed84113a3_v1028_aee.so")
            } else emptySet()
            ZipFile(vendorAar).use { zip ->
                val entries = zip.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
                val plugins = entries.filter { it.startsWith(prefix) && it.endsWith("_aee.so") }
                    .map { it.removePrefix(prefix) }
                val cores = entries.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
                    .filter { it.startsWith("libAIKIT", ignoreCase = true) && it.endsWith(".so", ignoreCase = true) }
                check(entries.count { it == "classes.jar" } == 1 &&
                    cores == listOf("libAIKIT.so") &&
                    expected.all { required -> plugins.count { it == required } == 1 } &&
                    plugins.all { it in expected || it in excludedPlugins }) {
                    "$sdk.aar must contain classes.jar, one arm64 AIKit core and the $channel ability plugins: $expected"
                }
            }
        }
    }
    tasks.matching { it.name.startsWith("pre$channelName") && it.name.endsWith("Build") }.configureEach {
        dependsOn(verifySdk)
    }
}
