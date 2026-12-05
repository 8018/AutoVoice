// settings.gradle.kts
pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google(); mavenCentral()
        // 讯飞离线命令词 AIKit.aar（本地厂商 SDK，不入库，见 .gitignore）
        flatDir { dirs("adapter-iflytek/libs") }
    }
}
rootProject.name = "AutoVoice"
include(
    ":voice-core",
    ":local-command-rules",
    ":voice-engine-api",
    ":voice-engine",
    ":gateway-client",
    ":message-dispatch",
    ":business-core",
    ":dm",
    ":voice-business",
    ":tts",
    ":audio-frontend",
    ":audio-frontend-legacy",
    ":adapter-webrtc",
    ":adapter-firered",
    ":adapter-iflytek",
    ":iflytek-sdk-stub",
    ":app",
)
