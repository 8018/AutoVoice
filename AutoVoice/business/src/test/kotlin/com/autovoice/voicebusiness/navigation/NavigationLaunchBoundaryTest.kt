package com.autovoice.voicebusiness.navigation

import java.io.File
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The Gradle boundary task runs this suite even when the rest of :business:test is filtered out. */
class NavigationLaunchBoundaryTest {
    private val app = "app/src/main/kotlin/com/autovoice/app"
    private val runtime = "$app/navigation/NavigationRuntime.kt"
    private val legacyPanel = "$app/ui/NavigationRuntimePanel.kt"
    private val assembly = "$app/MainViewModel.kt"

    @Test fun productionLaunchSitesAreConfinedToTheMapAdapterAndTheRegisteredEffect() {
        val root = File("..").canonicalFile
        val files = listOf("app", "business", "dm").flatMap { module ->
            root.resolve("$module/src").walkTopDown().filter {
                it.isFile && it.extension in setOf("kt", "java") &&
                    !it.relativeTo(root.resolve("$module/src")).invariantSeparatorsPath
                        .substringBefore('/').contains("test", ignoreCase = true)
            }
        }
        val sources = files.associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() }
        assertTrue(runtime in sources && assembly in sources && legacyPanel in sources, "missing production sources")
        sources.forEach { (path, code) -> verify(path, code) }
    }

    @Test fun extraPhysicalCallsAndUnregisteredMethodReferencesAreRejected() {
        for (code in listOf(
            "map.start(request)", "map ?. start ( request )", "NavigationMapPort::start",
            "val vendor: AndroidNavigationMap = sdk; vendor.start(request)",
            "navigationRuntime.dispatchStart(op, trip, plan, path) { true }",
            "val direct = runtime::dispatchStart", "runtime.start(plan, path)",
            "navi.startNaviWithPath(mode, paths)", "NavigationExecutor.handoffUri(trip)",
            """open("androidamap://navi?sourceApplication=direct")""",
        )) {
            assertThrows(IllegalStateException::class.java, { verify("$app/ui/BadScreen.kt", code) }, code)
        }
        val legacy = "runtime.start(plan.request.id, route.id)"
        verify(legacyPanel, legacy)
        assertThrows(IllegalStateException::class.java) { verify(legacyPanel, "$legacy\n$legacy") }
        verify(assembly, "NavigationEffects(\n start = navigationRuntime::dispatchStart,\n)")
        assertThrows(IllegalStateException::class.java) { verify(assembly, "val direct = navigationRuntime::dispatchStart") }
        verify("$app/ui/Player.kt", "player.start() // map.start(request)")
    }

    // Strip comments and string literals while keeping map URI literals visible to the check.
    private val nonCode = Regex("""/\*[\s\S]*?\*/|//[^\r\n]*|"(?:\\.|[^"\\])*""" + "\"")
    private val physicalCall = Regex("""(?:\.|::)(?:dispatchStart|startNavi\w*|handoffUri)\b""")
    private val namedMap = Regex("""(?:[mM]ap|[rR]untime|sdk|adapter|port)(?:\?|!!)?(?:\.start\(|::start\b)""")
    private val mapType = Regex("""NavigationMapPort|AndroidNavigationMap|AmapNavigationMap|MapStart""")

    private fun verify(path: String, source: String) {
        val executor = "business/src/main/kotlin/com/autovoice/voicebusiness/navigation/NavigationExecutor.kt"
        val sdk = "app/src/amap/kotlin/com/autovoice/app/navigation/AmapNavigationMap.kt"
        var code = nonCode.replace(source) { token ->
            if (token.value.startsWith('"') && path != executor) {
                check("androidamap:" !in token.value && "amapuri:" !in token.value) { "Direct map URI in $path" }
            }
            ""
        }.replace(Regex("""\s+"""), "")
        // Remove only one known site, so copying a permitted call in the same file still fails.
        code = when (path) {
            legacyPanel -> code.replaceFirst("runtime.start(plan.request.id,route.id)", "")
            runtime -> code.replaceFirst("adapter.start(request)", "")
                .replaceFirst("NavigationExecutor.handoffUri(trip)", "")
            sdk -> code.replaceFirst("navi.startNaviWithPath(NaviType.GPS,paths)", "")
            assembly -> code.replaceFirst(Regex("""NavigationEffects\((?:start=)?navigationRuntime::dispatchStart(?=[,)])"""), "")
            else -> code
        }
        val mapStart = if (mapType.containsMatchIn(code)) Regex("""\.start\(|::start\b""") else namedMap
        check(!physicalCall.containsMatchIn(code) && !mapStart.containsMatchIn(code)) {
            "Direct navigation launch in $path. Route the committed operation through NavigationEffects."
        }
    }
}
