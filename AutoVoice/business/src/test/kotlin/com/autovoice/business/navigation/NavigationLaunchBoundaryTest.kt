package com.autovoice.business.navigation

import com.google.gson.JsonParser
import java.io.File
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The Gradle boundary task runs this suite even when the rest of :business:test is filtered out. */
class NavigationLaunchBoundaryTest {
    private val app = "app/src/main/kotlin/com/autovoice/app"
    private val runtime = "$app/navigation/NavigationRuntime.kt"
    private val coordinator = "business/src/main/kotlin/com/autovoice/business/navigation/NavigationMapCoordinator.kt"
    private val assembly = "$app/MainViewModel.kt"

    @Test fun productionLaunchSitesAreConfinedToTheMapAdapterAndTheRegisteredEffect() {
        val root = File("..").canonicalFile
        val graph = root.resolve("../shared/architecture/module-graph.json")
        val modules = JsonParser.parseString(graph.readText()).asJsonObject
            .getAsJsonObject("android").getAsJsonObject("modules").keySet()
        val files = modules.flatMap { path ->
            val module = path.removePrefix(":").replace(':', '/')
            root.resolve("$module/src").walkTopDown().filter {
                it.isFile && it.extension in setOf("kt", "java") &&
                    !it.relativeTo(root.resolve("$module/src")).invariantSeparatorsPath
                        .substringBefore('/').contains("test", ignoreCase = true)
            }
        }
        val sources = files.associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() }
        assertTrue(runtime in sources && assembly in sources && coordinator in sources, "missing production sources")
        sources.forEach { (path, code) -> verify(path, code) }
        // The root verification task supplies every production variant, even for a filtered test run.
        System.getProperty("navigation.production.classes")?.let { paths ->
            val roots = paths.split(File.pathSeparator).map(::File)
            check(roots.any { it.resolve("com/autovoice/app/navigation/NavigationRuntime.class").isFile })
            roots.forEach { root ->
                root.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach {
                    NavigationBytecode.verify(it.readBytes())
                }
            }
        }
    }

    @Test fun extraPhysicalCallsAndUnregisteredMethodReferencesAreRejected() {
        for (code in listOf(
            "fun invoke(m: AndroidNavigationMap, r: MapStart) = with(m) { start(r) }",
            "map.start(request)", "map ?. start ( request )", "NavigationMapPort::start",
            "val vendor: AndroidNavigationMap = sdk; vendor.start(request)",
            "navigationRuntime.dispatchStart(op, trip, plan, path) { true }",
            "val direct = runtime::dispatchStart", "runtime.start(plan, path)",
            "navi.startNaviWithPath(mode, paths)", "NavigationHandoff.handoffUri(trip)",
            """open("androidamap://navi?sourceApplication=direct")""",
        )) {
            assertThrows(IllegalStateException::class.java, { verify("$app/ui/BadScreen.kt", code) }, code)
        }
        assertThrows(IllegalStateException::class.java) {
            verify("$app/ui/NavigationRuntimePanel.kt", "runtime.start(plan.request.id, route.id)")
        }
        assertThrows(IllegalStateException::class.java) { verify(runtime, "adapter.start(request)") }
        assertThrows(IllegalStateException::class.java) {
            verify(coordinator, "adapter.start(request); adapter.start(request)")
        }
        verify(assembly, "NavigationEffects(\n start = navigationRuntime::dispatchStart,\n)")
        assertThrows(IllegalStateException::class.java) { verify(assembly, "val direct = navigationRuntime::dispatchStart") }
        verify("$app/ui/Player.kt", "player.start() // map.start(request)")
    }

    private class Implicit {
        fun launch(map: NavigationMapPort, request: MapStart) = with(map) { start(request) }
    }

    private class Reference {
        fun launchClass() = (NavigationMapPort::start).javaClass
    }

    @Test fun bytecodeRejectsImplicitReceiversAndCallableReferences() {
        for (type in listOf(Implicit::class.java, Reference().launchClass())) {
            val bytes = requireNotNull(type.getResourceAsStream("/" + type.name.replace('.', '/') + ".class"))
                .use { it.readBytes() }
            assertThrows(IllegalStateException::class.java) { NavigationBytecode.verify(bytes) }
        }
    }

    // Strip comments and string literals while keeping map URI literals visible to the check.
    private val nonCode = Regex("""/\*[\s\S]*?\*/|//[^\r\n]*|"(?:\\.|[^"\\])*""" + "\"")
    private val physicalCall = Regex("""(?:\.|::)(?:dispatchStart|startNavi\w*|handoffUri)\b""")
    private val namedMap = Regex("""(?:[mM]ap|[rR]untime|sdk|adapter|port)(?:\?|!!)?(?:\.start\(|::start\b)""")
    private val mapType = Regex("""NavigationMapPort|AndroidNavigationMap|AmapNavigationMap|MapStart""")

    private fun verify(path: String, source: String) {
        val handoff = "business/src/main/kotlin/com/autovoice/business/navigation/NavigationHandoff.kt"
        val sdk = "app/src/amap/kotlin/com/autovoice/app/navigation/AmapNavigationMap.kt"
        var code = nonCode.replace(source) { token ->
            if (token.value.startsWith('"') && path != handoff) {
                check("androidamap:" !in token.value && "amapuri:" !in token.value) { "Direct map URI in $path" }
            }
            ""
        }.replace(Regex("""\s+"""), "")
        // Remove only one known site, so copying a permitted call in the same file still fails.
        code = when (path) {
            coordinator -> code.replaceFirst("adapter.start(request)", "")
                .replaceFirst("NavigationHandoff.handoffUri(trip)", "")
            sdk -> code.replaceFirst("navi.startNaviWithPath(NaviType.GPS,paths)", "")
            assembly -> code.replaceFirst(Regex("""NavigationEffects\((?:start=)?navigationRuntime::dispatchStart(?=[,)])"""), "")
            else -> code
        }
        val mapStart = if (mapType.containsMatchIn(code)) Regex("""\bstart\(|::start\b""") else namedMap
        check(!physicalCall.containsMatchIn(code) && !mapStart.containsMatchIn(code)) {
            "Direct navigation launch in $path. Route the committed operation through NavigationEffects."
        }
    }
}
