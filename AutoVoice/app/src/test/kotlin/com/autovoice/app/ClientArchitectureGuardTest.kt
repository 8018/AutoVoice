package com.autovoice.app

import com.autovoice.business.api.DialogueTask
import com.autovoice.business.api.TaskKey
import com.autovoice.business.api.TaskStatus
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Source-structure and import-level architecture guards for the Android client (AutoVoice).
 * Strips comments before checking imports/packages so comments never trigger false positives.
 */
class ClientArchitectureGuardTest {
    @Test
    fun arbitersDelegateBusinessDecisions() {
        val commands = JsonParser.parseString(repoRoot.resolve("shared/contracts/operations.json").readText())
            .asJsonObject.getAsJsonArray("operations").map { it.asJsonObject }
            .filter { it["localRule"].asBoolean }
        val literals = commands.flatMap { listOf(it["domain"].asString, it["intent"].asString) } + "退出"
        val commandDecision = Regex(
            """\b(?:domain|getDomain|isWindowPower|isDialogueExit|isNavigationStop|isImmediateLocalCommand|""" +
                """LocalCommandRules|DeviceCandidate|DeviceCommand)\b|"(?:${literals.distinct().joinToString("|") { Regex.escape(it) }})"""",
        )
        for (sample in listOf("""intent.domain == "window" """, """"conversation" == intent.domain""",
                "intent.isDialogueExit()", "val d = intent.domain",
                """nlu.intent.intent == "exit_dialogue" """, """intent.component2() == "navigation" """)) {
            assertTrue(commandDecision.containsMatchIn(sample), sample)
        }
        val arbiters = productionSources("engine").filter {
            "/voiceengine/arbiter/" in it.invariantSeparatorsPath ||
                Regex("""(?m)^\s*package\s+com\.autovoice\.voiceengine\.arbiter\b""").containsMatchIn(stripComments(it.readText()))
        }.toList()
        assertTrue(arbiters.map { it.name }.containsAll(listOf("OnDeviceRaceArbiter.kt", "TranscriptArbiter.kt")))
        val violations = arbiters.flatMap { file ->
            stripComments(file.readText()).lines().mapNotNull { line ->
                if (commandDecision.containsMatchIn(line)) "${file.name} ${line.trim()}" else null
            }
        }
        assertTrue(violations.isEmpty(), "Delegate command decisions to CandidatePolicy: $violations")
    }

    private val repoRoot: File = locateRepoRoot()
    private val androidRoot: File = repoRoot.resolve("AutoVoice")
    private val freeze = JsonParser.parseString(
        repoRoot.resolve("shared/architecture/contracts-freeze.json").readText(),
    ).asJsonObject

    @Test
    fun appConsumersDoNotDependOnRootAssembly() {
        val consumer = Regex("""(?m)^\s*package\s+com\.autovoice\.app\.(?:ui|health|navigation|presentation|theme)\b""")
        val rootReference = Regex("""\bcom\.autovoice\.app\.(?:[A-Z]\w*|\*|[a-z]\w*(?![\w.]))""")
        fun rootDependency(code: String): String? {
            if (!consumer.containsMatchIn(code)) return null
            return rootReference.find(code.replace(consumer, ""))?.value
        }
        for (pkg in listOf("ui", "health", "navigation", "presentation", "theme")) {
            val header = "package com.autovoice.app.$pkg\n"
            assertTrue(rootDependency(header + "import com.autovoice.app.R") != null)
            assertTrue(rootDependency(header + "val flag = com.autovoice.app.BuildConfig.DEBUG") != null)
            assertTrue(rootDependency(header + "import com.autovoice.app.theme.AutoVoiceColors") == null)
        }
        val violations = productionSources("app").mapNotNull { file ->
            rootDependency(stripComments(file.readText()))?.let { "${file.name}: $it" }
        }.toList()
        assertTrue(violations.isEmpty(), "Inject root dependencies into app consumers: $violations")
    }

    @Test
    fun navigationQuestionOnlyRendersPresentationAndForwardsEvents() {
        val question = productionSources("app").single { it.name == "NavigationQuestion.kt" }
        val code = stripComments(question.readText())
        assertTrue(listOf("MainViewModel", "NavigationRuntime", "navigationRuntime", "routeSummary(", "uiState")
            .none { it in code },
            "NavigationQuestion must receive projected summaries and callbacks from its host.")
    }

    @Test
    fun streamsExposeTypedFramesOnly() {
        for (module in listOf("common/api", "business", "tts")) {
            for (file in productionSources(module)) {
                val code = stripComments(file.readText())
                assertTrue(listOf("GatewayMessage", "news_stream", "document_stream", "tts_response", "dataBase64")
                    .none { it in code }, "[ARCH-GUARD-A16] $file Remediation: decode stream frames in :common.")
            }
        }
    }

    @Test
    fun navigationInputAndPlanningHaveSingleBusinessOwners() {
        val app = productionSources("app").filter { it.parentFile?.name == "navigation" }
        val business = productionSources("business")
        val adapter = stripComments(app.single { it.name == "NavigationInputController.kt" }.readText())
        val session = stripComments(business.single { it.name == "NavigationInputSession.kt" }.readText())
        val routes = stripComments(business.single { it.name == "NavigationRouteSession.kt" }.readText())
        assertTrue("NavigationInputSession(" in adapter && "override fun adopt(" in session &&
            "NavigationTiming.PLAN_TIMEOUT_MS" in routes && "elapsedMs()" in routes &&
            listOf("android.", "com.autovoice.app.", "NavigationWire", "com.google.gson", "GatewayMessage")
                .none { it in session || it in routes },
            "[ARCH-GUARD-A19] Remediation: keep input adoption and planning time in JVM navigation.")
        for (file in app) {
            val code = stripComments(file.readText())
            assertTrue(listOf("DialogActResolver.", "SavedPlaceCommand.parse(", "TripEvent.SavedShortcut(",
                "继续刚才的导航", "返回上一个任务", "刚才(?:那个)", "STOP_NAVIGATION_COMMANDS")
                .none { it in code },
                "[ARCH-GUARD-A19] $file Remediation: delegate navigation choices to the business session.")
        }
    }

    @Test
    fun onlyVoiceTurnsMayEnterTheTripEditParser() {
        val policy = Regex("""\b(?:TripEditPolicy|TripEditor|RouteQuestion)\b|\benum\s+class\s+ExternalRouteAction\b""")
        val parser = Regex("""\baccept\s*\(|::\s*accept\b""")
        val bypass = Regex("""(?:\.|::)\s*(?:fromMap|fromExternal)\b""")
        for (file in productionSources("app")) {
            val source = stripComments(file.readText())
            assertTrue(!policy.containsMatchIn(source) && !bypass.containsMatchIn(source) &&
                !(("InTripEditing" in source || "ExternalRouteAction" in source) && parser.containsMatchIn(source)),
                "[ARCH-GUARD-A22] $file Remediation: pass typed route actions to the business session.")
        }
        val navigation = productionSources("business").filter {
            it.parentFile?.name == "navigation" || "com/autovoice/business/navigation/" in it.invariantSeparatorsPath
        }
        val owners = navigation.flatMap { file ->
            parser.findAll(stripComments(file.readText())).map { file.name }
        }.sorted().toList()
        assertTrue(owners == listOf("InTripEditing.kt", "NavigationInputSession.kt"),
            "[ARCH-GUARD-A22] $owners Remediation: declare the edit parser once and enter it only on voice adoption.")
    }

    @Test
    fun navigationEditsAreCoordinatedInBusiness() {
        val runtime = productionSources("app").single { it.name == "NavigationRuntime.kt" }
        val support = productionSources("app").single { it.name == "NavigationRuntimeSupport.kt" }
        val adapter = stripComments(runtime.readText() + support.readText())
        val business = productionSources("business").filter { it.parentFile?.name == "navigation" }
        val mapOwner = stripComments(business.single { it.name == "NavigationMapCoordinator.kt" }.readText())
        val presentation = stripComments(business.single { it.name == "NavigationPresentation.kt" }.readText())
        assertTrue("NavigationMapCoordinator<AndroidNavigationMap>" in adapter &&
            "voiceCommand(" in presentation && "currentSearch(" in mapOwner &&
            listOf("SearchWindow", "parsePresentationVoiceCommand", "NAVIGATION_VOICE_COMMANDS",
                "navigationVolumePattern", "30_000", "30_001", "12_000", "还剩多少公里", "确认结束导航").none { it in adapter },
            "[ARCH-GUARD-A18] Remediation: keep navigation intent, freshness and expiry in business.")
        val viewModel = productionSources("app").single { it.name == "MainViewModel.kt" }
        val dispatch = productionSources("app").single { it.name == "NavigationDispatch.kt" }
        val dispatchCode = stripComments(dispatch.readText())
        assertTrue("NavigationEvidenceAdapter" in dispatchCode &&
            listOf("REVALIDATE", "REFINE", "evidenceRefs", "candidateIds").none { it in dispatchCode },
            "[ARCH-GUARD-A15] Remediation: share the evidence codec across edit and departure verification.")
        val dispatchOwner = stripComments(business.single { it.name == "TripDispatcher.kt" }.readText())
        assertTrue("TripDispatcher(" in dispatchCode && "RoutePreparation(" in dispatchOwner &&
            listOf("RoutePlan(", "provenRequirements", "RoutePreference.", "bindSdkPlan", "Routing.").none { it in dispatchCode },
            "[ARCH-GUARD-A17] Remediation: decide route eligibility and expiry in :business.")
        val routePolicy = stripComments(productionSources("business").single { it.name == "RoutePreparation.kt" }.readText())
        assertTrue(listOf("import android.", "com.autovoice.app.", "com.google.gson", "NavigationWire").none { it in routePolicy },
            "[ARCH-GUARD-A17] Remediation: use the typed route planning port.")
        val code = stripComments(runtime.readText())
        assertTrue("NavigationEditCoordinator(" in mapOwner && "TripEditPolicy" !in code &&
            "confirmedPreview" !in code && "submitting" !in code &&
            "REVALIDATE" !in stripComments(viewModel.readText()),
            "[ARCH-GUARD-A13] Remediation: own edit authorization in business and encode evidence in the wire adapter.")
        val coordinator = productionSources("business").single { it.name == "NavigationEditCoordinator.kt" }
        val core = stripComments(coordinator.readText())
        assertTrue(listOf("import android.", "com.autovoice.app.", "com.google.gson", "NavigationWire").none { it in core },
            "[ARCH-GUARD-A14] Remediation: use typed map and evidence ports.")
    }

    @Test
    fun navigationBusinessIsPlatformFreeAndAppDoesNotOwnLaunchPolicy() {
        val platform = Regex("""\b(?:android|androidx|com\.amap|com\.autovoice\.(?:app|gatewayclient|protocol)|okhttp3|retrofit2|org\.json)\.""")
        val policy = Regex("""\b(?:TripPreparation|RoutePreparation|NavigationMapLifecycle|ExternalNavigationHandoff|NavigationEditCoordinator|TripEditPolicy|NavigationRouteSession|TripEvidence|MapOperation\.(?:TRIP_AUTHORIZATION|SDK_SUBMIT|URI_SUBMIT))\b""")
        for (file in productionSources("business")) {
            val code = stripComments(file.readText())
            if (Regex("""package\s+com\.autovoice\.business\.navigation\b""").containsMatchIn(code)) {
                assertTrue(!platform.containsMatchIn(code) &&
                    (file.name == "SavedNavigationPlaceStore.kt" || "com.google.gson" !in code),
                    "[ARCH-GUARD-A22] $file Remediation: inject a typed map, evidence or scheduling port.")
            }
        }
        for (file in productionSources("app")) {
            val code = stripComments(file.readText())
            assertTrue(!policy.containsMatchIn(code),
                "[ARCH-GUARD-A22] $file Remediation: delegate launch and recovery policy to business.")
        }
    }

    private val uiPackage = Regex("""(?m)^\s*package\s+com\.autovoice\.app\.(?:ui|presentation|theme)\b""")
    private val protocol = Regex(
        """\b(?:com\.google\.gson|okhttp3|retrofit2|org\.json)\s*\.|\b(?:ActionExecutionGateway|ClimateCommandEncoder)\b""" +
            """|["'](?:domain|intent|operation|slots|actions)\\?["']\s*:""",
    )

    // Only the immediate child of src denotes a source set. Package names are unrestricted.
    private val testSourceSet = Regex("""(?:test|androidTest)(?:Amap|Open|Iflytek)?(?:Debug|Release)?""")

    private fun productionSources(module: String) = productionFiles(androidRoot.resolve("$module/src"))

    private fun productionFiles(src: File) = src.walkTopDown()
        .onEnter { it.parentFile != src || !testSourceSet.matches(it.name) }
        .filter { it.isFile && it.extension in setOf("kt", "java") }

    @Test
    fun productionPackagesNamedLikeTestsStillReceiveProtocolChecks(@org.junit.jupiter.api.io.TempDir src: File) {
        val report = "kotlin/com/autovoice/app/ui/testdrive/Report.kt"
        for (set in listOf("main", "testdrive", "test", "testDebug", "testAmap", "androidTestIflytek")) {
            val file = src.resolve("$set/$report")
            file.parentFile!!.mkdirs()
            file.writeText("package com.autovoice.app.ui.testdrive\nimport com.google.gson.Gson")
        }
        val violations = productionFiles(src).filter {
            val code = stripComments(it.readText())
            uiPackage.containsMatchIn(code) && protocol.containsMatchIn(code)
        }.map { it.relativeTo(src).invariantSeparatorsPath }.toSet()
        assertTrue(violations == setOf("main/$report", "testdrive/$report"), violations.toString())
    }

    @Test
    fun uiMustUseTypedActionsInEveryProductionSourceSet() {
        val sources = productionSources("app").map { it to stripComments(it.readText()) }
            .filter { uiPackage.containsMatchIn(it.second) }.toList()
        assertTrue(sources.isNotEmpty(), "No production UI sources inspected")
        val violations = sources.filter { (_, code) -> protocol.containsMatchIn(code) }
        assertTrue(violations.isEmpty(), "[ARCH-GUARD-A10] Pass typed actions to business: " +
            violations.map { it.first.relativeTo(repoRoot) })
        val panel = sources.single { it.first.name == "ClimatePanel.kt" }.second
        assertTrue(Regex("""\(\s*ClimateAction\s*\)\s*->\s*Unit""").containsMatchIn(panel))
    }

    @Test
    fun protocolCheckCoversQualifiedNamesAndInlinePayloads() {
        for (code in listOf("com.google.gson.Gson()", "okhttp3.Request()", "org.json.JSONObject()",
            """{"domain":"window"}""", """{\"actions\":[]}""", "ClimateCommandEncoder.encode(action)")) {
            assertTrue(protocol.containsMatchIn(code), code)
        }
    }

    @Test
    fun appModuleNeverDirectlyInstantiatesActionExecutionGateway() {
        val forbidden = Regex("""\bActionExecutionGateway\b""")
        val violations = mutableListOf<String>()
        productionSources("app").forEach { file ->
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
    fun taskDomainAccessorsMatchDmBytecodeGuard() {
        // A24 tracks getDomain and component2. A reordered data class must update the guard too.
        val task = DialogueTask(TaskKey("session", "record", 1), "window", TaskStatus.EXECUTING, null, "context")
        assertTrue(task.component2() == task.domain &&
            task.javaClass.getMethod("getDomain").invoke(task) == task.domain,
            "[ARCH-GUARD-A24] Remediation: align DmBytecodeBoundary with DialogueTask domain accessors.")
    }

    @Test
    fun dmModuleNeverImportsAndroidOrConcreteBusinessPackages() {
        val forbiddenImport = Regex(
            """^\s*import\s+(android\.|androidx\.|okhttp3\.|retrofit2\.|com\.autovoice\.business\.(climate|window|vehicle|navigation)\.|com\.autovoice\.voicebusiness\.navigation\.)""",
            RegexOption.MULTILINE,
        )
        val violations = mutableListOf<String>()
        productionSources("dm").forEach { file ->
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

        listOf(androidRoot, repoRoot.resolve("shared")).asSequence().flatMap { root ->
            root.walkTopDown().onEnter { dir ->
                dir.name !in setOf("build", ".gradle", ".kotlin", ".idea", "node_modules", "test", "androidTest", "testAmap")
            }
        }
            .filter { it.isFile && it.extension in setOf("kt", "java") }
            .forEach { file ->
                val rel = if (file.startsWith(androidRoot)) file.relativeTo(androidRoot).invariantSeparatorsPath
                    else file.relativeTo(repoRoot).invariantSeparatorsPath
                if (!rel.contains("/src/")) return@forEach
                val modulePath = ":" + rel.substringBefore("/src/").replace('/', ':')
                val match = packagePattern.find(stripComments(file.readText())) ?: return@forEach
                packageToModules.getOrPut(match.groupValues[1]) { sortedSetOf() }.add(modulePath)
            }

        assertTrue(packageToModules["com.autovoice.business.navigation"] == setOf(":business"),
            "[ARCH-GUARD-A12] Remediation: keep navigation business logic in :business.")
        assertTrue(packageToModules.keys.none { it == "com.autovoice.voicebusiness" ||
            it.startsWith("com.autovoice.voicebusiness.") },
            "[ARCH-GUARD-A12] Remediation: use com.autovoice.business or com.autovoice.dm.")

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

    @Test
    fun onlyBusinessAdvancesMapReceiptsAndStopState() {
        val app = productionSources("app")
        val runtime = stripComments(app.single { it.name == "NavigationRuntime.kt" }.readText())
        val transitions = Regex("""\.\s*(reserveStop|restoreStart|reserveStart|startFailed|invalidateProgress)\s*\(""")
        val owner = stripComments(productionSources("business").single { it.name == "NavigationMapCoordinator.kt" }.readText())
        assertTrue("NavigationMapCoordinator<AndroidNavigationMap>" in runtime &&
            "NavigationMapLifecycle(" in owner && "lifecycle.onMapEvent(" in owner &&
            app.none { transitions.containsMatchIn(stripComments(it.readText())) },
            "[ARCH-GUARD-A22] Remediation: keep receipt, recovery and stop transitions in :business.")
    }

    @Test
    fun navigationDecisionsShareDomainEligibilityAndElapsedTime() {
        val app = productionSources("app")
        val root = stripComments(app.single { it.name == "MainViewModel.kt" }.readText())
        val adapter = stripComments(app.single { it.name == "NavigationInputController.kt" }.readText())
        val domain = productionSources("navigation-domain").map { stripComments(it.readText()) }.joinToString()
        val clock = Regex("""\b(?:uptimeMillis|currentTimeMillis|wallClock|Clock\.system\w*|Instant\.now)\b""")
        val decisions = productionSources("business").filter { it.parentFile?.name == "navigation" } +
            app.filter { it.name in setOf("NavigationDispatch.kt", "NavigationInputController.kt", "NavigationRuntime.kt", "AmapExitService.kt",
                "AmapStartPolicy.kt", "AmapExitPolicy.kt") }
        for (file in decisions) {
            assertTrue(!clock.containsMatchIn(stripComments(file.readText())),
                "[ARCH-GUARD-A20] $file Remediation: use the injected elapsed clock for decisions.")
        }
        assertTrue(Regex("""navigationRuntime\.elapsedMs\b""").findAll(root).count() >= 4 &&
            "state.canOfferStart" in adapter && "state.canOfferStart" in domain &&
            !Regex("""stops\s*\.\s*(size|singleOrNull)\b""").containsMatchIn(adapter),
            "[ARCH-GUARD-A20] Remediation: wire dispatcher time and consume domain start eligibility.")
    }
}
