// settings.gradle.kts
pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google(); mavenCentral()
        // 讯飞离线命令词 AIKit.aar（本地厂商 SDK，不入库，见 .gitignore）
        flatDir { dirs("engine/adapter-iflytek/libs") }
    }
}
rootProject.name = "AutoVoice"
includeBuild("../shared")
include(
    ":voice-core",
    ":engine:local-command-rules",
    ":engine:api",
    ":engine:android",
    ":engine:channels",
    ":engine",
    ":common",
    ":common:android",
    ":common:api",
    ":business:api",
    ":dm",
    ":business",
    ":navigation-domain",
    ":tts",
    ":tts:api",
    ":tts:android",
    ":engine:audio-frontend",
    ":engine:audio-frontend-legacy",
    ":engine:adapter-webrtc",
    ":engine:adapter-firered",
    ":engine:adapter-iflytek",
    ":engine:iflytek-sdk-stub",
    ":app",
)
