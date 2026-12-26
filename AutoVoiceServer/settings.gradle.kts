pluginManagement { repositories { mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { mavenCentral() } }
rootProject.name = "AutoVoiceServer"
includeBuild("../shared")
include(":contracts", ":contracts-skill", ":contracts-invite", ":business-catalog", ":arbitration", ":session", ":llm", ":asr-gateway", ":tts-gateway", ":nlu-gateway", ":climate-domain", ":gateway", ":app", ":tts-server", ":telemetry")
include(":skill-mcp", ":capability-navigation")
include(":skill-manager")
include(":agent-loop")
include(":contracts-asr", ":contracts-dialogue", ":contracts-tools")
include(":navigation-domain", ":navigation-model")
include(":business-dialogue")
include(":speech-classic")
include(":content-safety")
include(":speech-qwen-omni")
