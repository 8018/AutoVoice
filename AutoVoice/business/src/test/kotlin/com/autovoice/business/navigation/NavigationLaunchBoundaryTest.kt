package com.autovoice.business.navigation

import com.google.gson.JsonParser
import java.io.File
import org.objectweb.asm.Opcodes.*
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
            "navi.calculateDriveRoute(origin, end, via, mode, listener)", "navi::calculateDriveRoute",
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
        fun launch(map: NavigationMapPort, request: MapStart) = with(map) { start(request) { true } }
    }

    private class ImplicitEdit {
        fun launch(map: NavigationMapPort, edit: MapEdit) = with(map) { commitEdit(edit) { true } }
    }

    private class ImplicitUri {
        fun launch(intent: PreparedNavigationUri) = with(intent) { open() }
    }

    private class Reference {
        fun launchClass() = (NavigationMapPort::start).javaClass
    }

    @Test fun bytecodeRejectsImplicitReceiversAndCallableReferences() {
        for (type in listOf(Implicit::class.java, ImplicitEdit::class.java, ImplicitUri::class.java, Reference().launchClass())) {
            val bytes = requireNotNull(type.getResourceAsStream("/" + type.name.replace('.', '/') + ".class"))
                .use { it.readBytes() }
            assertThrows(IllegalStateException::class.java) { NavigationBytecode.verify(bytes) }
        }
    }

    // Compile the removed API shape to exercise both real Kotlin bridge and callable reference bytecode.
    private class LegacyEdit {
        fun commitEdit(key: String, trip: NavigationTrip, failed: () -> Unit = {}) {
            if (key.isBlank() || trip.destination.name.isBlank()) failed()
        }
    }
    private class DefaultEdit {
        fun submit(map: LegacyEdit, trip: NavigationTrip) = map.commitEdit("current", trip)
    }
    private class ExplicitEdit {
        fun submit(map: LegacyEdit, trip: NavigationTrip) = map.commitEdit("current", trip) {}
    }
    private class NonMapEdit {
        fun commitEdit(value: String = "saved") = value
        fun submit() = commitEdit()
    }

    @Test fun coordinatorsExposeNoTicketlessSubmissionAndTicketsCannotBeConstructedByCallers() {
        for (type in listOf(NavigationMapCoordinator::class.java, NavigationEditCoordinator::class.java)) {
            assertTrue(type.methods.none { it.name.substringBefore('$') in setOf("commitEdit", "editVerification") })
        }
        assertTrue(InTripEditing.Ticket::class.java.constructors.none { !it.isSynthetic })
        assertTrue(NavigationMapCoordinator::class.java.methods.single { it.name == "prepareEditVerification" }
            .parameterTypes.contentEquals(arrayOf(InTripEditing.Ticket::class.java, EditEvidencePort::class.java)))
    }

    @Test fun bytecodeRejectsTicketlessEditsIncludingDefaultArgumentsAndReferences() {
        for (type in listOf(DefaultEdit::class.java, ExplicitEdit::class.java, (LegacyEdit::commitEdit).javaClass,
                (NavigationMapPort::commitEdit).javaClass)) {
            assertRejected(type, "A21")
        }
        assertRejected((NavigationEditCoordinator::prepareVerification).javaClass, "A21")
        assertRejected((NavigationMapCoordinator<*>::prepareEditVerification).javaClass, "A21")
        verifyClass(NonMapEdit::class.java)
    }

    @Test fun bytecodeRejectsParserCallsInSubpackagesAndReferencesButAllowsTypedEvents() {
        assertRejected(com.autovoice.business.navigation.map.ParserBypass::class.java, "A22")
        assertRejected((InTripEditing::accept).javaClass, "A22")
        assertRejected((InTripEditing::presented).javaClass, "A22")
        assertRejected((InTripEditing::click).javaClass, "A22")
        verifyClass(NavigationInputSession::class.java)
    }

    private fun assertRejected(type: Class<*>, rule: String) {
        val failure = assertThrows(IllegalStateException::class.java) { verifyClass(type) }
        assertTrue("[ARCH-GUARD-$rule]" in failure.message.orEmpty(), failure.message)
    }

    private fun verifyClass(type: Class<*>) {
        val bytes = requireNotNull(type.getResourceAsStream("/" + type.name.replace('.', '/') + ".class"))
            .use { it.readBytes() }
        NavigationBytecode.verify(bytes)
    }

    @Test fun evenTheRegisteredSdkAdapterCannotSubmitBeforeAuthorizationOrAfterMoreSdkWork() {
        fun adapter(vararg calls: String): ByteArray {
            val writer = org.objectweb.asm.ClassWriter(0)
            writer.visit(V17, ACC_PUBLIC, "com/autovoice/app/navigation/AmapNavigationMap", null, "java/lang/Object", null)
            val body = writer.visitMethod(ACC_PUBLIC, "start", "()V", null, null)
            body.visitCode()
            val denied = org.objectweb.asm.Label()
            for (call in calls) {
                body.visitInsn(ACONST_NULL)
                if (call == "authorize" || call == "ignored") {
                    body.visitMethodInsn(INVOKEINTERFACE, "com/autovoice/business/navigation/MapAuthorization", "invoke", "()Z", true)
                } else {
                    body.visitMethodInsn(INVOKEVIRTUAL, "com/amap/api/navi/AMapNavi", call, "()Z", false)
                }
                if (call == "authorize") body.visitJumpInsn(IFEQ, denied) else body.visitInsn(POP)
            }
            body.visitLabel(denied)
            body.visitInsn(RETURN)
            body.visitMaxs(1, 1)
            body.visitEnd()
            writer.visitEnd()
            return writer.toByteArray()
        }
        NavigationBytecode.verify(adapter("authorize", "startNaviWithPath"))
        assertThrows(IllegalStateException::class.java) { NavigationBytecode.verify(adapter("ignored", "startNaviWithPath")) }
        assertThrows(IllegalStateException::class.java) { NavigationBytecode.verify(adapter("startNaviWithPath")) }
        assertThrows(IllegalStateException::class.java) {
            NavigationBytecode.verify(adapter("authorize", "selectRouteWithIndex", "startNaviWithPath"))
        }
    }

    // Strip comments and string literals while keeping map URI literals visible to the check.
    private val nonCode = Regex("""/\*[\s\S]*?\*/|//[^\r\n]*|"(?:\\.|[^"\\])*""" + "\"")
    private val physicalCall = Regex("""(?:\.|::)(?:dispatchStart|calculateDriveRoute|startNavi\w*|handoffUri)\b""")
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
            coordinator -> code.replaceFirst("adapter.start(request,authorize)", "")
                .replaceFirst("NavigationHandoff.handoffUri(trip)", "")
            sdk -> code.replaceFirst("navi.startNaviWithPath(NaviType.GPS,paths)", "")
                .replaceFirst("navi.calculateDriveRoute(origin,destination,waypoints,strategy)", "")
            assembly -> code.replaceFirst(Regex("""NavigationEffects\((?:start=)?navigationRuntime::dispatchStart(?=[,)])"""), "")
            else -> code
        }
        val mapStart = if (mapType.containsMatchIn(code)) Regex("""\bstart\(|::start\b""") else namedMap
        check(!physicalCall.containsMatchIn(code) && !mapStart.containsMatchIn(code)) {
            "Direct navigation launch in $path. Route the committed operation through NavigationEffects."
        }
    }
}
