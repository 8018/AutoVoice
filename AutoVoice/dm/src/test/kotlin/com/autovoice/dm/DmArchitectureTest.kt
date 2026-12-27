package com.autovoice.dm

import com.autovoice.business.api.DialogueTask
import com.autovoice.business.api.OperationId
import com.autovoice.voicecore.DeviceCommand
import com.autovoice.voicecore.Intent
import java.io.File
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private val categories = mapOf("news" to 2)

/** Machine-checkable architectural constraints for the DM kernel. */
class DmArchitectureTest {
    private class ImmediateBranch { fun decide(intent: Intent) = intent.isImmediateLocalCommand() }
    private class CandidateBranch {
        fun decide(intent: Intent) = com.autovoice.voicecore.DeviceCandidate.from("t", intent).result
    }
    private class ClassifierBranch {
        fun decide(intent: Intent) = com.autovoice.voicecore.DeviceCandidate.classify(intent)
    }
    private class StopTextBranch {
        fun decide(text: String) = text in DeviceCommand.STOP_NAVIGATION_COMMANDS
    }

    @Test
    fun rejectsCandidateShortcuts() {
        for (type in listOf(ImmediateBranch::class.java, CandidateBranch::class.java,
                ClassifierBranch::class.java, StopTextBranch::class.java)) {
            assertTrue(violations(type).isNotEmpty(), type.name)
        }
    }

    private class WindowBranch { fun decide(intent: Intent) = intent.domain == "window" }
    private class NavigationBranch { fun decide(intent: Intent) = intent.domain == "navigation" }
    private class ActionBranch { fun decide(intent: Intent) = intent.intent == "power_on" }
    private class DestructuredBranch {
        fun decide(input: Intent): Boolean {
            val (_, domain, action) = input
            return domain == "window" && action == "power_on"
        }
    }
    private class WindowHelper { fun decide(intent: Intent) = DeviceCommand.WINDOW_POWER_ON.matches(intent) }
    private class StopHelper { fun decide(intent: Intent) = DeviceCommand.NAVIGATION_STOP_NAVIGATION.matches(intent) }
    private class OperationBranch { fun operation() = OperationId.WINDOW_POWER_ON }
    private class Forwarder {
        // Forward window, navigation and news without branching.
        fun forward(intent: Intent) = intent
        fun schema(input: Intent) = input.component1()
        fun generic(input: Triple<String, String, String>) = input.component2() to input.component3()
        fun unknown(intent: Intent) = intent.isUnknown()
        fun exit() = OperationId.CONVERSATION_EXIT_CHAT
        val domain = "generic"
        fun listenWindow() = domain
    }

    private class TaskDecisions {
        fun lower(t: DialogueTask<*>) = t.domain.lowercase() == "window"
        fun upper(t: DialogueTask<*>) = "WINDOW" == t.domain.uppercase(java.util.Locale.ROOT)
        fun allow(t: DialogueTask<*>) = t.domain == "window"
        fun compare(t: DialogueTask<*>) = t.domain.compareTo("window", ignoreCase = true) == 0
        fun alias(t: DialogueTask<*>, fallback: Boolean): Boolean {
            val domain = if (fallback) "generic" else t.domain
            return "navigation".equals(domain)
        }

        fun destructure(t: DialogueTask<*>): Boolean {
            val (_, domain) = t
            return domain.equals("climate", ignoreCase = true)
        }

        fun dispatch(t: DialogueTask<*>) = when (t.domain) {
            "window" -> 1
            "news" -> 2
            "travel" -> 3
            else -> 0
        }
    }

    private object Membership {
        private val reserved = setOf("window", "conversation")
        private val initialized = mutableSetOf<String>()
        init {
            initialized.add("travel")
        }

        fun initializedField(t: DialogueTask<*>) = t.domain in initialized
        fun direct(t: DialogueTask<*>) = if (t.domain in setOf("window", "conversation")) 1 else 2
        fun field(t: DialogueTask<*>) = t.domain !in reserved
        fun reverse(t: DialogueTask<*>) = "news" in setOf(t.domain, "misc")
        fun single(t: DialogueTask<*>) = setOf("navigation").contains(t.domain)
        fun array(t: DialogueTask<*>) = t.domain in arrayOf("travel", "other")
        fun jdk(t: DialogueTask<*>) = t.domain in java.util.Set.of("window", "other")
        fun mutable(t: DialogueTask<*>): Boolean {
            val names = mutableSetOf<String>()
            names.add("climate")
            return names.contains(t.domain)
        }

        fun copy(t: DialogueTask<*>) = t.domain in listOf("window", "other").toMutableSet()
        fun constructed(t: DialogueTask<*>) = t.domain in HashSet(listOf("window", "misc"))
        fun bulk(t: DialogueTask<*>): Boolean {
            val names = mutableListOf<String>()
            names.addAll(setOf("navigation").toHashSet())
            return t.domain !in names
        }
        fun conditional(t: DialogueTask<*>, reset: Boolean): Boolean {
            val names = listOf("conversation").toMutableList()
            if (reset) names.clear()
            return t.domain in names
        }

        fun alias(t: DialogueTask<*>, flag: Boolean): Boolean {
            val (_, domain) = t
            val names = listOf("other", "CLIMATE")
            val choices = if (flag) listOf("generic") else names
            return domain.uppercase() !in choices
        }
    }

    private object MapDecisions {
        private val category = "conversation"
        private val choices = mapOf(category to 1, "window" to 2)
        private val initialized = mutableMapOf<String, Int>()
        init {
            initialized["travel"] = 3
        }

        fun direct(t: DialogueTask<*>) = mapOf("window" to 1, "news" to 2)[t.domain]
        fun contains(t: DialogueTask<*>) = mapOf("window" to 1).containsKey(t.domain)
        fun reverse(t: DialogueTask<*>) = "window" in mapOf(t.domain to 1)
        fun reverseGet(t: DialogueTask<*>) = mutableMapOf(t.domain to 2).toMap()["travel"]
        fun field(t: DialogueTask<*>) = t.domain in initialized
        fun topLevel(t: DialogueTask<*>) = HashMap(categories)[t.domain]
        fun fieldKey(t: DialogueTask<*>) = mapOf(category to 1).getValue(t.domain)
        fun reverseField(t: DialogueTask<*>) = mapOf(t.domain to 1).getOrDefault(category, 0)
        fun keys(t: DialogueTask<*>) = t.domain in choices.keys
        fun copied(t: DialogueTask<*>) = HashMap(choices).containsKey(t.domain)
        fun jdk(t: DialogueTask<*>) = java.util.Map.of("other", 1, "climate", 2)[t.domain]
        fun entries(t: DialogueTask<*>) = java.util.Map.ofEntries(java.util.Map.entry("news", 1))[t.domain]
        fun pairs(t: DialogueTask<*>) = listOf(Pair("navigation", 1)).toMap()[t.domain]
        fun built(t: DialogueTask<*>) = buildMap { put("window", 2) }[t.domain]
        fun fallback(t: DialogueTask<*>, useTable: Boolean): Int {
            val (_, key) = t
            val table = if (useTable) choices else mapOf("external_stream" to 1)
            return table.getOrDefault(key.lowercase(), 0)
        }
        fun conditional(t: DialogueTask<*>, reset: Boolean): Boolean {
            val table = mutableMapOf<String, Int>()
            table.putAll(choices)
            if (reset) table.clear()
            return t.domain !in table
        }
    }

    private class MapForwarder {
        private val choices = mapOf("external_stream" to 1)
        fun unrelated(t: DialogueTask<*>) = choices[t.domain]
        private val reused = mutableMapOf("window" to 1)
        fun reset(t: DialogueTask<*>): Boolean {
            reused.clear()
            return t.domain in reused
        }
        fun display(t: DialogueTask<*>, label: String, emit: (String) -> Unit): String? {
            emit(t.domain)
            return mapOf("label" to "window", "value" to t.domain)[label]
        }
        fun generic(t: DialogueTask<*>) = mapOf("external_stream" to "window").getOrDefault(t.domain, "news")
        fun value(t: DialogueTask<*>) = java.util.Map.of("value", t.domain)["window"]
        fun branchFree(t: DialogueTask<*>) = mapOf("window" to t.domain)
        fun cleared(t: DialogueTask<*>): Boolean {
            val table = mutableMapOf("window" to 1)
            val alias = table
            alias.clear()
            table["external_stream"] = 2
            return t.domain in table
        }
    }

    @Test
    fun rejectsTaskDomainMapLookups() {
        val calls = DmBytecodeBoundary.violations(listOf(
            bytes(MapDecisions::class.java),
            bytes(MapForwarder::class.java),
            javaClass.getResourceAsStream("DmArchitectureTestKt.class")!!.use { it.readBytes() },
        ))
        for ((method, domain) in listOf("direct" to "window", "direct" to "news", "contains" to "window",
                "reverse" to "window", "reverseGet" to "travel", "field" to "travel", "keys" to "window",
                "copied" to "conversation", "jdk" to "climate", "pairs" to "navigation", "built" to "window",
                "topLevel" to "news", "fieldKey" to "conversation", "reverseField" to "conversation", "entries" to "news",
                "fallback" to "window", "conditional" to "conversation")) {
            assertTrue(calls.any { "[ARCH-GUARD-A24]" in it && "MapDecisions.$method:" in it &&
                Regex(""":\d+ compares DialogueTask\.domain to $domain\.""").containsMatchIn(it) },
                "missed $method/$domain in $calls")
        }
        assertTrue(calls.none { "MapForwarder." in it }, calls.toString())
    }

    private object StaticChoices {
        val routes = mapOf("window" to 1)
        val category = "conversation"
        val display = mapOf("external_stream" to "window")
    }

    private class Receiver(t: DialogueTask<*>) {
        val routes = mutableMapOf("conversation" to 1)
        private val names = mutableSetOf("window")
        private val key = t.domain
        fun captured() = mapOf("window" to 1)[key]
        fun otherSet(t: DialogueTask<*>, other: Receiver): Boolean {
            other.names.clear()
            return t.domain in names
        }
        fun otherMap(t: DialogueTask<*>, other: Receiver): Int? {
            other.routes.clear()
            return routes[t.domain]
        }
        fun reverse(t: DialogueTask<*>, other: Receiver): Int? {
            routes.clear()
            return other.routes[t.domain]
        }
    }

    private class PropertyLookups {
        fun objectMap(t: DialogueTask<*>) = StaticChoices.routes[t.domain]
        fun objectKey(t: DialogueTask<*>) = mapOf(StaticChoices.category to 1)[t.domain]
        fun instance(t: DialogueTask<*>, data: Receiver) = t.domain in data.routes
        fun legalDisplay(t: DialogueTask<*>) = StaticChoices.display[t.domain]
        fun legalClear(t: DialogueTask<*>, data: Receiver): Int? {
            val alias = data
            alias.routes.clear()
            data.routes["external_stream"] = 1
            return data.routes[t.domain]
        }
    }

    @Test
    fun resolvesSimpleGettersAndKeepsClearLocalToItsReceiver() {
        val calls = DmBytecodeBoundary.violations(
            listOf(Receiver::class.java, StaticChoices::class.java, PropertyLookups::class.java).map(::bytes)
        )
        for ((method, domain) in listOf("Receiver.captured" to "window", "Receiver.otherSet" to "window",
                "Receiver.otherMap" to "conversation", "Receiver.reverse" to "conversation",
                "PropertyLookups.objectMap" to "window", "PropertyLookups.objectKey" to "conversation",
                "PropertyLookups.instance" to "conversation")) {
            assertTrue(calls.any { "[ARCH-GUARD-A24]" in it && "$method:" in it &&
                Regex(""":\d+ compares DialogueTask\.domain to $domain\.""").containsMatchIn(it) },
                "missed $method/$domain in $calls")
        }
        assertTrue(calls.none { "PropertyLookups.legal" in it }, calls.toString())
    }

    private class TaskForwarder {
        fun cleared(t: DialogueTask<*>): Int {
            val names = mutableSetOf("window")
            names.clear()
            names.add("external_stream")
            return if (t.domain in names) 1 else 2
        }

        fun generic(t: DialogueTask<*>, listenWindow: String, emit: (Set<String>) -> Unit): Boolean {
            val names = setOf("window", "conversation")
            emit(setOf("window", t.domain))
            val controls = arrayOf("external_stream", "other")
            val nested = listOf<Any>(names)
            return listenWindow in names && t.domain !in controls && t.domain !in nested
        }

        fun compare(t: DialogueTask<*>, listenWindow: String) =
            t.domain.compareTo("external_stream", ignoreCase = true) == 0 &&
                listenWindow.compareTo("window", ignoreCase = true) == 0

        fun forward(t: DialogueTask<*>, emit: (String) -> Unit, listenWindow: String): Boolean {
            emit(t.domain.lowercase())
            emit(t.domain)
            println("window: ${t.domain}")
            if (listenWindow.uppercase() == "WINDOW") return false
            return t.domain == "external_stream" && listenWindow == "window"
        }
    }

    @Test
    fun rejectsTaskDomainDecision() {
        val calls = violations(TaskDecisions::class.java)
        for ((method, domain) in listOf("allow" to "window", "alias" to "navigation", "destructure" to "climate",
                "lower" to "window", "upper" to "WINDOW", "compare" to "window",
                "dispatch" to "window", "dispatch" to "news", "dispatch" to "travel")) {
            assertTrue(calls.any { "[ARCH-GUARD-A24]" in it && "TaskDecisions.$method:" in it &&
                Regex(""":\d+ """).containsMatchIn(it) && domain in it }, "missed $method/$domain in $calls")
        }
        checkMembership()
        val allowed = violations(TaskForwarder::class.java)
        assertTrue(allowed.isEmpty(), allowed.toString())
    }

    private fun checkMembership() {
        val calls = violations(Membership::class.java)
        for ((method, domain) in listOf("direct" to "window", "direct" to "conversation",
                "alias" to "CLIMATE", "single" to "navigation", "reverse" to "news",
                "initializedField" to "travel", "copy" to "window", "constructed" to "window",
                "bulk" to "navigation", "conditional" to "conversation",
                "jdk" to "window", "field" to "window", "array" to "travel", "mutable" to "climate")) {
            assertTrue(calls.any { "[ARCH-GUARD-A24]" in it && "Membership.$method:" in it &&
                Regex(""":\d+ """).containsMatchIn(it) && domain in it }, "missed $method/$domain in $calls")
        }
    }

    @Test
    fun rejectsIntentMethodReference() {
        val calls = violations((Intent::isImmediateLocalCommand)::class.java)
        assertTrue(calls.any { it.endsWith("Intent.isImmediateLocalCommand") }, calls.toString())
    }

    private fun bytes(type: Class<*>) =
        type.getResourceAsStream("/" + type.name.replace('.', '/') + ".class")!!.use { it.readBytes() }

    private fun violations(type: Class<*>) = DmBytecodeBoundary.violations(bytes(type))

    @Test
    fun `detects business decisions but permits forwarding and dialogue control`() {
        for (type in listOf(WindowBranch::class.java, NavigationBranch::class.java, ActionBranch::class.java,
                WindowHelper::class.java, StopHelper::class.java, OperationBranch::class.java)) {
            assertTrue(violations(type).isNotEmpty(), type.name)
        }
        val calls = violations(DestructuredBranch::class.java)
        for (component in listOf("component2", "component3")) assertTrue(calls.any { it.endsWith("Intent.$component") })
        assertTrue(violations(Forwarder::class.java).isEmpty())
    }

    @Test
    fun `AC-ARCH-3 DM contains no domain branches or domain state`() {
        val classes = System.getProperty("dm.mainClasses").split(File.pathSeparatorChar)
            .flatMap { File(it).walkTopDown().filter { f -> f.isFile && f.extension == "class" }.toList() }
        assertTrue(classes.isNotEmpty(), "Missing compiled DM production classes")
        val violations = DmBytecodeBoundary.violations(classes.map { it.readBytes() })
        assertTrue(violations.isEmpty(), violations.joinToString("\n"))

        val sources = File("src/main").walkTopDown().filter { it.extension in setOf("kt", "java") }
        for (file in sources) {
            val term = domainTerm(file.readText())
            assertTrue(term == null, "$file contains domain term $term")
        }
    }

    @Test
    fun `domain state check preserves strings and ignores comments and listening windows`() {
        assertTrue(domainTerm("/* navigation */ val listenWindow = 1 // news") == null)
        assertTrue(domainTerm("val url = \"https://host\"; val awaitingNews = true") != null)
        assertTrue(domainTerm("val marker = \"/*\"; val state = \"travel\"") != null)
        assertTrue(domainTerm("val windowPower = true") != null)
    }

    private fun domainTerm(source: String): String? {
        // Match quoted tokens first so comment delimiters inside literals remain ordinary text.
        val token = Regex("""(?s)"{3}.*?"{3}|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])'|//[^\r\n]*|/\*.*?\*/""")
        val code = token.replace(source) { if (it.value.startsWith('/')) " " else it.value }.lowercase()
        return listOf("navigation", "news", "climate", "travel", "awaitingnews", "newswaiting",
            "windowpower", "window_power", "awaitingwindow", "windowwaiting").firstOrNull { it in code }
    }

    @Test
    fun `AC-ARCH-4 dialogue snapshot and task coordinator retain only session record ver`() {
        val files = listOf(
            "src/main/kotlin/com/autovoice/dm/dialog/DialogueStateMachine.kt",
            "src/main/kotlin/com/autovoice/dm/dialog/TaskCoordinator.kt",
            "src/main/kotlin/com/autovoice/dm/dialog/TurnAdmissionGate.kt",
            "../business/api/src/main/kotlin/com/autovoice/business/api/TaskContracts.kt",
        )
        assertFalse(File("../business/api/src/main/kotlin/com/autovoice/business/api/TaskCoordinator.kt").exists())
        val aliases = listOf("interactionid", "turnid", "listenwindowgeneration", "taskid", "planid", "effectid")
        for (name in files) {
            val file = File(name)
            assertTrue(file.isFile, "task identity source $name missing")
            val text = file.readText().lowercase()
            for (alias in aliases) {
                assertFalse(text.contains(alias), "$name contains legacy alias $alias")
            }
        }
    }
}
