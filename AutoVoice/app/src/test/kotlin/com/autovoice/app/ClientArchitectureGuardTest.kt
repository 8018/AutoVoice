package com.autovoice.app

import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Source-structure and import-level architecture guards for the Android client (AutoVoice).
 * Strips comments before checking imports/packages so comments never trigger false positives.
 */
class ClientArchitectureGuardTest {
    private val repoRoot: File = locateRepoRoot()
    private val androidRoot: File = repoRoot.resolve("AutoVoice")
    private val freeze = JsonParser.parseString(
        repoRoot.resolve("shared/architecture/contracts-freeze.json").readText(),
    ).asJsonObject

    @Test
    fun uiPackageNeverImportsNetworkOrJsonProtocolLibrariesOutsideFrozenBaseline() {
        val allowed = freeze.getAsJsonArray("allowedAndroidUiProtocolFiles")
            .map { it.asString }.toSet()
        val uiDir = androidRoot.resolve("app/src/main/kotlin/com/autovoice/app/ui")
        val forbiddenImport = Regex("""^\s*import\s+(com\.google\.gson\.|okhttp3\.|retrofit2\.|com\.autovoice\.business\.ActionExecutionGateway\b)""", RegexOption.MULTILINE)
        val violations = mutableListOf<String>()
        uiDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val rel = file.relativeTo(repoRoot).invariantSeparatorsPath
            if (rel in allowed) return@forEach
            val stripped = stripComments(file.readText())
            forbiddenImport.findAll(stripped).forEach { match ->
                violations += "$rel -> ${match.value.trim()}"
            }
        }
        assertTrue(
            violations.isEmpty(),
            "[ARCH-GUARD-A10] UI files must not import Gson/OkHttp/Retrofit or protocol executors: $violations. " +
                "Remediation: emit typed UI actions and encode/execute business commands inside :business.",
        )
    }

    @Test
    fun appModuleNeverDirectlyInstantiatesActionExecutionGateway() {
        val appDir = androidRoot.resolve("app/src/main/kotlin")
        val forbidden = Regex("""\bActionExecutionGateway\b""")
        val violations = mutableListOf<String>()
        appDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val stripped = stripComments(file.readText())
            if (forbidden.containsMatchIn(stripped)) {
                violations += file.relativeTo(repoRoot).invariantSeparatorsPath
            }
        }
        assertTrue(
            violations.isEmpty(),
            "[ARCH-GUARD-A13] :app must not directly use ActionExecutionGateway: $violations. " +
                "Remediation: keep command idempotency and routing inside :business.",
        )
    }

    @Test
    fun dmModuleNeverImportsAndroidOrConcreteBusinessPackages() {
        val dmDir = androidRoot.resolve("dm/src/main/kotlin")
        val forbiddenImport = Regex(
            """^\s*import\s+(android\.|androidx\.|okhttp3\.|retrofit2\.|com\.autovoice\.business\.(climate|window|vehicle|navigation)\.|com\.autovoice\.voicebusiness\.navigation\.)""",
            RegexOption.MULTILINE,
        )
        val violations = mutableListOf<String>()
        dmDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val rel = file.relativeTo(repoRoot).invariantSeparatorsPath
            val stripped = stripComments(file.readText())
            forbiddenImport.findAll(stripped).forEach { match ->
                violations += "$rel -> ${match.value.trim()}"
            }
        }
        assertTrue(
            violations.isEmpty(),
            "[ARCH-GUARD-A11] :dm must remain pure JVM and domain-agnostic: $violations. " +
                "Remediation: depend only on :voice-core and :*:api contracts.",
        )
    }

    @Test
    fun noUnexpectedSplitPackagesAcrossAndroidModules() {
        val allowedSplits = freeze.getAsJsonArray("allowedAndroidSplitPackages")
            .map { it.asString }.toSet()
        val packagePattern = Regex("""^\s*package\s+([a-zA-Z0-9_.]+)""", RegexOption.MULTILINE)
        val packageToModules = linkedMapOf<String, MutableSet<String>>()

        androidRoot.walkTopDown()
            .onEnter { dir -> dir.name !in setOf("build", ".gradle", ".kotlin", ".idea", "test", "androidTest", "testAmap") }
            .filter { it.isFile && it.extension in setOf("kt", "java") }
            .forEach { file ->
                val rel = file.relativeTo(androidRoot).invariantSeparatorsPath
                if (!rel.contains("/src/")) return@forEach
                val modulePath = ":" + rel.substringBefore("/src/").replace('/', ':')
                val match = packagePattern.find(stripComments(file.readText())) ?: return@forEach
                packageToModules.getOrPut(match.groupValues[1]) { sortedSetOf() }.add(modulePath)
            }

        val violations = packageToModules
            .filter { (pkg, modules) -> modules.size > 1 && pkg !in allowedSplits }
            .map { (pkg, modules) -> "$pkg -> $modules" }

        assertTrue(
            violations.isEmpty(),
            "[ARCH-GUARD-A12] Unexpected split package(s) across Android modules: $violations. " +
                "Remediation: give each Gradle module a unique Kotlin package namespace (do not add to allowedAndroidSplitPackages).",
        )
    }

    private fun stripComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            val c = source[i]
            val next = if (i + 1 < source.length) source[i + 1] else '\u0000'
            if (c == '/' && next == '/') {
                i += 2
                while (i < source.length && source[i] != '\n') i++
                continue
            }
            if (c == '/' && next == '*') {
                i += 2
                while (i + 1 < source.length && !(source[i] == '*' && source[i + 1] == '/')) i++
                i += 2
                continue
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    private fun locateRepoRoot(): File {
        var dir: File? = File("").canonicalFile
        repeat(6) {
            val current = dir ?: return@repeat
            if (current.resolve("shared/architecture/contracts-freeze.json").isFile) return current
            dir = current.parentFile
        }
        error("Cannot locate repository root containing shared/architecture/contracts-freeze.json from ${File("").canonicalPath}")
    }
}
