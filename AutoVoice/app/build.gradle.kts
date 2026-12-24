import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Properties
import java.net.URI
import java.util.zip.ZipFile
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) FileInputStream(f).use { load(it) }
}
fun quoted(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
val selfHosted = providers.gradleProperty("selfHostedGateway").orNull.orEmpty()
val inviteOrigin = (providers.gradleProperty("inviteOrigin").orNull
    ?: if (selfHosted.isEmpty()) localProps.getProperty("invite.origin", "") else "").removeSuffix("/")
require(inviteOrigin.isEmpty() || selfHosted.isEmpty()) { "Choose one cloud mode" }
if (inviteOrigin.isNotEmpty()) {
    val origin = URI(inviteOrigin)
    require(origin.scheme == "https" && origin.host != null && origin.rawUserInfo == null &&
        origin.rawPath.isEmpty() && origin.rawQuery == null && origin.rawFragment == null)
}
if (selfHosted.isNotEmpty()) {
    val gateway = URI(selfHosted)
    require(gateway.scheme in setOf("ws", "wss") && gateway.host != null && gateway.rawUserInfo == null &&
        gateway.rawQuery == null && gateway.rawFragment == null)
}
val privateSdk = (providers.gradleProperty("privateSdkCredentials").orNull
    ?: localProps.getProperty("privateSdkCredentials", "false")) == "true"
fun gatewayAuthToken(): String = System.getenv("AUTOVOICE_GATEWAY_AUTH_TOKEN")
    ?: localProps.getProperty("gateway.authToken", "")
// Telemetry 2.0 ingest token: local.properties `telemetry.accessToken` or env. Never logged.
fun telemetryAccessToken(): String = System.getenv("AUTOVOICE_TELEMETRY_TOKEN")
    ?: localProps.getProperty("telemetry.accessToken", "")

// 本地 debug 默认属于开发环境；CI 可为 main 明确生成连接生产的验收 APK。
// release 无条件绑定生产，不能被环境变量切到 dev。
fun debugOnlineConfigAsset(): String =
    if (System.getenv("AUTOVOICE_APP_ENV") == "prod") "demo-full.json" else "demo-dev.json"

// The navigation SDK is opt-in so the external-map build stays small and builds offline.
val amapAndroidKey = if (!privateSdk) "" else System.getenv("AUTOVOICE_AMAP_ANDROID_KEY")
    ?: localProps.getProperty("amap.androidKey", "")
val amapLocalJar = providers.gradleProperty("amapNavigationSdkJar").orNull
val amapEnabled = amapAndroidKey.isNotBlank() ||
    providers.gradleProperty("includeAmapNavigationSdk").orNull == "true" || amapLocalJar != null
val amapSdkArchive = configurations.create("amapNavigationSdkArchive") {
    isCanBeConsumed = false
    isTransitive = false
}
val amapBuildDir = layout.buildDirectory.dir("generated/amapNavigationSdk")
if (amapEnabled) {
    dependencies.add(
        amapSdkArchive.name,
        amapLocalJar?.let { files(it) }
            ?: "com.amap.api:navi-3dmap-location-search:11.3.100_3dmap11.3.100_loc11.3.101_sea9.8.1",
    )
}
val extractAmapSdk by tasks.registering(Sync::class) {
    from({ zipTree(amapSdkArchive.singleFile) }) { include("assets/**", "lib/arm64-v8a/**") }
    into(amapBuildDir)
}
if (amapEnabled) tasks.named("preBuild").configure { dependsOn(extractAmapSdk) }

val amapSdkClasses by tasks.registering(Jar::class) {
    from({ zipTree(amapSdkArchive.singleFile) }) {
        exclude("assets/**", "lib/**", "META-INF/**", ".DS_Store")
    }
    archiveFileName.set("amap-navigation-classes.jar")
    destinationDirectory.set(layout.buildDirectory.dir("intermediates/amapNavigationSdk"))
}

android {
    namespace = "com.autovoice.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.autovoice.app"
        if (providers.gradleProperty("devNavigationProbe").orNull == "true") {
            testApplicationId = "com.autovoice.app.navprobe"
        }
        minSdk = 26
        targetSdk = 34
        buildConfigField("boolean", "NEWS_STREAM",
            (providers.gradleProperty("enableNewsStream").orNull?.toBoolean() ?: false).toString())
        buildConfigField("boolean", "LONG_TEXT_REVEAL",
            (providers.gradleProperty("enableLongTextReveal").orNull?.toBoolean() ?: false).toString())
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += "arm64-v8a" }

        // 真机 instrumented 测试（Task 48：Silero VAD 真机验证）
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // 接入令牌不进入配置资产；本地从 local.properties 注入，CI/发行从环境变量注入。
        buildConfigField("String", "AMAP_ANDROID_KEY", quoted(amapAndroidKey))
        manifestPlaceholders["amapLocationServiceEnabled"] = amapAndroidKey.isNotBlank().toString()
        buildConfigField("String", "INVITE_ORIGIN", quoted(inviteOrigin))
        buildConfigField("String", "SELF_HOSTED_GATEWAY", quoted(selfHosted))
        buildConfigField("String", "GATEWAY_AUTH_TOKEN", quoted(if (selfHosted.isEmpty()) "" else gatewayAuthToken()))
        buildConfigField("String", "TELEMETRY_ACCESS_TOKEN", quoted(if (selfHosted.isEmpty()) "" else telemetryAccessToken()))

    }

    flavorDimensions += "speechChannel"
    productFlavors {
        create("iflytek") { dimension = "speechChannel" }
        create("open") {
            dimension = "speechChannel"
            minSdk = 27
            applicationIdSuffix = ".open"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
        // 调试构建开关（BuildConfig.DEBUG）——弱网调试 hook 仅 debug 暴露（Task 20 裁定）
        buildConfig = true
    }

    buildTypes {
        getByName("debug") {
            enableUnitTestCoverage = true
            buildConfigField("boolean", "LONG_TEXT_REVEAL",
                (providers.gradleProperty("enableLongTextReveal").orNull?.toBoolean()
                    ?: (debugOnlineConfigAsset() == "demo-dev.json")).toString())
            // 环境由构建类型绑定，手机端不提供服务器切换入口。
            buildConfigField("String", "ONLINE_CONFIG_ASSET", "\"${debugOnlineConfigAsset()}\"")
            // D03c:debug 保留明文 ws:// 例外(局域网/dev 栈联调)
            manifestPlaceholders["usesCleartextTraffic"] = "true"
        }
        getByName("release") {
            isMinifyEnabled = false
            buildConfigField("String", "ONLINE_CONFIG_ASSET", "\"demo-full.json\"")
            // D03c:发布构建禁用非必要明文,生产走 wss://
            manifestPlaceholders["usesCleartextTraffic"] = "false"
        }
    }

    if (providers.gradleProperty("engineDeviceTestFixtures").orNull == "true") {
        sourceSets.getByName("debug").assets.srcDir("src/engineDeviceTestFixtures/assets")
    }
    if (amapEnabled) {
        productFlavors.forEach { flavor ->
            sourceSets.getByName(flavor.name).manifest.srcFile("src/amap/AndroidManifest.xml")
        }
    }
    sourceSets.getByName("main").apply {
        java.srcDir(if (amapEnabled) "src/amap/kotlin" else "src/uriOnly/kotlin")
        if (amapEnabled) {
            assets.srcDir(extractAmapSdk.map { amapBuildDir.get().dir("assets") })
            jniLibs.srcDir(extractAmapSdk.map { amapBuildDir.get().dir("lib") })
        }
    }
    if (amapEnabled) sourceSets.getByName("test").java.srcDir("src/testAmap/kotlin")
    sourceSets.getByName("test").resources.srcDir("../../shared/fixtures")

    testOptions {
        // Jupiter runs the existing tests. Vintage hosts the Robolectric runner in debug.
        unitTests.isIncludeAndroidResources = true
        unitTests.all { it.useJUnitPlatform() }
        // android.jar 方法默认抛 "not mocked"；bridge 的 Log.d 弃帧路径在 JVM 单测里必须可用
        unitTests.isReturnDefaultValues = true
    }
}

androidComponents.onVariants(androidComponents.selector().withFlavor("speechChannel" to "iflytek")) { variant ->
    // The combined vendor AAR also ships AiSound and XTTS. This channel registers IVW and ESR.
    variant.packaging.jniLibs.excludes.addAll("**/libebd1bade4_v116_aee.so", "**/libed84113a3_v1028_aee.so")
}

// Robolectric's sandbox loads app classes without a code source. Keep platform
// bytecode out of the agent while recording app and cross-module coverage.
tasks.withType<Test>().configureEach {
    extensions.configure<JacocoTaskExtension> {
        isIncludeNoLocationClasses = true
        includes = listOf("com.autovoice.*")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

val forceIflytekStub = providers.gradleProperty("useIflytekStub").map { it == "true" }.orElse(false)
val verifyOpenReleaseInputs by tasks.registering(Exec::class) {
    group = "verification"
    description = "Checks trusted staged native inputs before Open Release APK or bundle packaging."
    workingDir(rootProject.projectDir)
    commandLine("python3", "tools/native/native_tools.py", "verify-release-staging")
}

tasks.matching { it.name == "packageOpenRelease" || it.name == "packageOpenReleaseBundle" }.configureEach {
    dependsOn(verifyOpenReleaseInputs)
}

// Both stock 2.2.17_rc6 cores failed the IVW + ESR device probe with these plugins.
// Include the Java API and supplier configuration so updated vendor packages can be evaluated.
fun verifyIflytekReleasePayload(aar: File) {
    val arm64 = "jni/arm64-v8a/"
    val incompatibleCores = setOf(
        "06bf11e35962e00802c362f82e8b0fe0726b3b1357733f92c84f98df6d7a9027",
        "49c807e0963eebbd198b8cd71b56994a545d9aad25d20c7603621e7cb75bd5aa",
    )
    val stockPayload = mapOf(
        arm64 + "libef7d69542_v10260_aee.so" to "56c285a6ff1dd81c8da40b20eef1aa2652d44f4fa03faefb60d3a7d4cdb9a348",
        arm64 + "libeabb2f029_v10170_aee.so" to "bd513f55d8d29da5a5f57175dee11f9caf55a0b008f229ce9b88c25cf46490b7",
        "classes.jar" to "a808c777eaeab1edbb19c8c472a57d34319819c8aa2992ad5e69affe8a439c86",
        "assets/supplierconfig.json" to "57e3df038b8a2e053a16896b0ff953c2f5f85a81085ba9b57f17b904dbdacf94",
    )
    ZipFile(aar).use { archive ->
        fun sha256(path: String): String? {
            val entry = archive.getEntry(path) ?: return null
            val digest = MessageDigest.getInstance("SHA-256")
            archive.getInputStream(entry).use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
        val stockCore = sha256(arm64 + "libAIKIT.so") in incompatibleCores
        check(!stockCore || !stockPayload.all { (path, expected) -> sha256(path) == expected }) {
            "Iflytek Release contains a known failing standalone IVW/ESR SDK combination. " +
                "Stage the vendor IVW + ESR runtime; use Iflytek Debug for device experiments."
        }
    }
}

for ((channel, sdk) in mapOf("Iflytek" to "AIKit", "Open" to "AIKit-wake")) {
    val verifySdk = tasks.register("verify${channel}ReleaseVendorSdk") {
        doLast {
            val aar = rootProject.file("engine/adapter-iflytek/libs/$sdk.aar")
            check(!forceIflytekStub.get() && aar.isFile) {
                "$channel Release requires the real engine/adapter-iflytek/libs/$sdk.aar"
            }
            if (channel == "Iflytek") verifyIflytekReleasePayload(aar)
        }
    }
    tasks.matching { it.name == "package${channel}Release" || it.name == "package${channel}ReleaseBundle" }
        .configureEach { dependsOn(verifySdk) }
}

dependencies {
    if (amapEnabled) implementation(files(amapSdkClasses.flatMap { it.archiveFile }))
    implementation(project(":voice-core"))
    implementation(project(":engine:android"))
    testImplementation(project(":engine"))
    implementation(project(":common"))
    implementation(project(":common:android"))
    implementation(project(":dm"))
    implementation(project(":business"))
    implementation(project(":navigation-domain"))
    implementation(project(":tts"))
    implementation(project(":tts:android"))
    testImplementation(project(":engine:channels"))
    androidTestImplementation(project(":engine:channels"))
    "androidTestIflytekImplementation"(project(":engine:audio-frontend-legacy"))
    "androidTestOpenImplementation"(project(":engine:adapter-firered"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.coroutines.core)
    // 装配 GatewayClient 需要 okhttp 类型；网关 decision 事件解析需要 gson（Task 20）
    implementation(libs.okhttp)
    implementation(libs.gson)
    implementation("io.noties.markwon:core:4.6.2")

    // compileOnly SDK interfaces do not propagate to the App JVM test runtime.
    for ((channel, sdk) in mapOf("Iflytek" to "AIKit", "Open" to "AIKit-wake")) {
        if (providers.gradleProperty("useIflytekStub").orNull == "true" ||
            !rootProject.file("engine/adapter-iflytek/libs/$sdk.aar").isFile) {
            add("test${channel}RuntimeOnly", project(":engine:iflytek-sdk-stub"))
        }
    }
    if (amapEnabled) {
        testImplementation("org.mockito:mockito-core:5.11.0")
        testImplementation("net.bytebuddy:byte-buddy:1.14.19")
        testImplementation("net.bytebuddy:byte-buddy-agent:1.14.19")
    }
    testImplementation(libs.junit)
    testDebugImplementation(libs.junit4)
    testDebugRuntimeOnly(libs.junit.vintage)
    testDebugImplementation(libs.robolectric)
    testDebugImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(libs.coroutines.test)
    // 桥接对账测试：MockWebServer 假扮网关推送 reply/error（Task 20 fix round）
    testImplementation(libs.mockwebserver)
    // TelemetryClient JVM 单测使用 JSONObject 检查请求体；mockable android.jar 的 org.json 是桩。
    testImplementation(libs.orgjson)

    // 真机 instrumented 测试（Task 48：Silero VAD 真机验证，确定性 wav 输入不走麦克风）
    androidTestImplementation(libs.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
