package com.autovoice.app.navigation
import com.autovoice.tts.api.*

import android.content.Context
import android.view.View
import com.autovoice.app.BuildConfig
import com.autovoice.business.api.AdoptedTurn
import com.autovoice.business.api.BusinessHandler
import com.autovoice.business.api.TaskKey
import com.autovoice.common.GatewayBridge
import com.autovoice.gatewayclient.*
import com.autovoice.navigation.*
import com.autovoice.tts.*
import com.autovoice.dm.ResponseDispatcher
import com.autovoice.business.navigation.*
import com.autovoice.business.navigation.NavigationOperation as TripOperation
import com.autovoice.voicecore.*
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.HexFormat

/** Replay every frozen variant through the production decoder, adoption, verification and map ports. */
class NavigationWireReplayTest {
    private fun sha256(bytes: ByteArray) =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun head(): String {
        val git = ProcessBuilder("git", "rev-parse", "HEAD").start()
        val result = git.inputStream.bufferedReader().use { it.readText() }.trim()
        assertEquals(0, git.waitFor())
        return result
    }

    private fun key(row: JsonObject) = listOf("backend", "caseId", "variant").joinToString("/") { row[it].asString }

    @TestFactory fun gatewayInputs(): List<DynamicTest> {
        val directory = System.getenv("NAV_REPLAY_DIR") ?: return listOf(
            DynamicTest.dynamicTest("gateway inputs unavailable") {
                assumeTrue(false, "Set NAV_REPLAY_DIR to fresh Classic and Omni gateway output")
            }
        )
        require(directory.isNotBlank()) { "NAV_REPLAY_DIR is blank" }
        val root = Path.of(directory)
        val indexFile = Path.of(System.getenv("NAV_REPLAY_CASES") ?: "../../shared/navigation-replay-cases.json")
        val index = JsonParser.parseString(indexFile.toFile().readText()).asJsonObject
        val commit = System.getenv("NAV_REPLAY_COMMIT") ?: head()
        assertTrue(Regex("[0-9a-f]{40}").matches(commit), "Expected a full replay commit")
        val rows = index["cases"].asJsonArray.map { it.asJsonObject }
        val cases = rows.associateBy(::key)
        assertEquals(rows.size, cases.size, "Duplicate indexed cases")
        val inputs = rows.map(::key)
        assertEquals(82, inputs.size, "Review the frozen matrix before changing coverage")
        assertEquals(inputs.size, inputs.distinct().size, "Duplicate gateway inputs")
        val actual = Files.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it) }.map { root.relativize(it).toString().replace('\\', '/') }
                .toList().toSet()
        }
        val names = listOf("manifest.json", "frames.jsonl", "expected.json")
        assertEquals(inputs.flatMap { id -> names.map { "$id/$it" } }.toSet(), actual,
            "Expected fresh gateway frames and no existing device results")
        return inputs.map { id ->
            val expected = cases.getValue(id)
            DynamicTest.dynamicTest(id) {
                val dir = root.resolve(id)
                val manifest = JsonParser.parseString(dir.resolve("manifest.json").toFile().readText()).asJsonObject
                val raw = Files.readAllBytes(dir.resolve("frames.jsonl"))
                val assertion = Files.readAllBytes(dir.resolve("expected.json"))
                assertEquals(id, key(manifest))
                assertFalse(manifest["skipped"]?.asBoolean == true)
                assertFalse(manifest["status"]?.asString?.lowercase() in setOf("failed", "skipped", "not_run"))
                assertEquals(commit, manifest["commit"].asString, "$id/manifest.json commit")
                assertEquals(index["policy"], manifest["policy"])
                val fallback = id.startsWith("omni/") || id in setOf("classic/A06/legacy-client",
                    "classic/A06/legacy-server", "classic/A06/disabled")
                assertEquals(if (fallback) "legacy" else "navigation_proposal_v1",
                    manifest["protocol"].asString)
                assertEquals(sha256(raw), manifest["framesSha256"].asString, "$id/frames.jsonl digest")
                assertEquals(sha256(assertion), manifest["expectedSha256"].asString, "$id/expected.json digest")
                assertEquals(expected, JsonParser.parseString(assertion.decodeToString()))
                assertEquals(expected["sourceCalls"], manifest["sourceCalls"])
                val lines = raw.decodeToString(throwOnInvalidSequence = true).removeSuffix("\n").lines()
                val case = manifest["caseId"].asString
                val variant = manifest["variant"].asString
                val hasQuery = case == "A05" || case == "G05-M"
                assertEquals(if (hasQuery) 2 else 1, lines.size, "$id frame count")
                val line = lines.first()
                val frame = JsonParser.parseString(line).asJsonObject
                assertEquals(expected["frame"], frame["type"])
                val payload = frame["payload"].asJsonObject
                val mixed = listOf("intent", "intents", "actionId", "dialogue", "action", "actions", "navigationAction")
                assertFalse(mixed.any { frame.has(it) || payload.has(it) })
                assertEquals("${expected["caseId"].asString}-${expected["variant"].asString}", payload["segmentId"].asString)
                assertEquals(expected["purpose"].isJsonNull, !payload.has("navigationProposal"))
                payload["navigationProposal"]?.asJsonObject?.let { proposal ->
                    assertEquals(payload["segmentId"], proposal["turnId"])
                    assertEquals(expected["purpose"], proposal["purpose"])
                    assertEquals(expected["requirements"], proposal["requirements"])
                    assertEquals(expected["stops"].asInt, proposal["stops"].asJsonArray.size())
                }
                val effects = dir.resolve("effects.jsonl")
                val evidence = Device(case, variant, lines.getOrNull(1)).use { it.replay(line, manifest) }
                val gson = GsonBuilder().serializeNulls().create()
                Files.write(effects, evidence.joinToString("\n", postfix = "\n") { gson.toJson(it) }.toByteArray(),
                    StandardOpenOption.CREATE_NEW)
                val result = Files.readAllLines(effects).map { JsonParser.parseString(it).asJsonObject }
                assertTrue(result.isNotEmpty(), "$id missing Android adoption evidence")
                for (field in listOf("caseId", "variant", "receipt")) {
                    assertEquals(expected[field], result.last()[field], "$id/effects.jsonl $field")
                }
                assertEquals(expected["sourceCalls"], result.first()["sourceCalls"])
                for (field in listOf("sdkStarts", "uriOpens", "stopCalls")) {
                    assertEquals(expected[field].asInt, result.sumOf { it[field].asInt }, "$id/effects.jsonl $field")
                }
            }
        }
    }

    @Test fun disablingProposalsAndReconnectingDropsTheOldDraftButKeepsTheRunningMap() {
        Device("X01", "rollback").use { it.rollback() }
    }

    /** The user input is a test stimulus, independent of the gateway's answer and expected receipt. */
    private fun utterance(id: String, variant: String) = when (id) {
        "G01", "A01", "A07", "A08" -> "导航到上海虹桥机场T2航站楼"
        "G02" -> "导航到三亚凤凰国际机场"
        "G03" -> "找北京的星巴克"
        "G04" -> "找北京南站附近的充电站"
        "G05" -> "先去上海虹桥站，再去静安寺，最后到外滩，别走高速。"
        "G05-M" -> "先去上海虹桥站，再去上海静安寺，最后到外滩，别走高速。"
        "G05-P" -> "只看看从上海虹桥站到静安寺再到外滩的路线，不走高速"
        "G06", "G07", "G08" -> when {
            variant == "search" -> "找样例"
            variant in setOf("voice", "text") && id == "G06" -> "第二个"
            variant in setOf("voice", "text") && id == "G08" -> "不要去第二个"
            else -> "导航到样例"
        }
        "G09" -> "导航到上海天气博物馆"
        "G10" -> "导航到杭州新闻大厦"
        "X01" -> if (variant == "stop") "结束导航" else "不用导航了。"
        "X02" -> "结束这次语音对话"
        "A02" -> if (variant == "mixed") "先回家再去公司" else "导航回家"
        "A03", "A04", "A06" -> "导航到样例"
        "A05" -> if (variant.startsWith("attribute")) "去现在营业的咖啡厅" else "去北京南站，到达至少20%电量"
        else -> error("Missing replay input for $id")
    }

    private class Socket(private val negotiated: Boolean, private val response: String? = null) : GatewaySocket, GatewaySocketTransport {
        lateinit var listener: GatewaySocketListener
        override fun open(url: String, listener: GatewaySocketListener): GatewaySocket {
            this.listener = listener
            return this
        }
        override fun send(text: String): Boolean {
            val hello = JsonParser.parseString(text).asJsonObject
            if (hello["type"].asString == "navigation_query") {
                val sent = hello["payload"].asJsonObject
                val frame = JsonParser.parseString(requireNotNull(response)).asJsonObject
                val body = frame["payload"].asJsonObject
                assertEquals("navigation_query_result", frame["type"].asString)
                assertNotNull(NavigationProposalWire.decode("navigation_query_result", body))
                assertEquals(sent["action"], body["action"])
                assertEquals(sent["queryRef"], body["queryRef"])
                val captured = body["navigationContext"].asJsonObject
                val actual = sent["navigationContext"].asJsonObject
                assertEquals(captured["base"].asJsonObject["revision"], actual["base"].asJsonObject["revision"])
                assertEquals(captured["expectationId"], actual["expectationId"])
                assertEquals(captured["turnId"], body["operationId"])
                // Only temporary session/operation/task IDs differ across the two JVMs.
                for (field in listOf("sessionId", "operationId", "navigationContext")) body.add(field, sent[field])
                body["resolution"]?.asJsonObject?.apply {
                    add("turnId", actual["turnId"])
                    add("base", actual["base"])
                }
                listener.onText(this, frame.toString())
                return true
            }
            assertEquals("hello", hello["type"].asString, "No replay may repeat a place lookup")
            val capabilities = if (negotiated) """["navigation_proposal_v1","text_recognition_v1"]""" else "[]"
            listener.onText(this, """{"type":"ready","payload":{"sessionId":"test","capabilities":$capabilities}}""")
            return true
        }
        override fun send(bytes: ByteArray) = error("No outgoing audio")
        override fun close(code: Int, reason: String) = true
        override fun cancel() = Unit
    }

    private fun decode(raw: String, turn: String, negotiated: Boolean): Reply = runBlocking {
        val socket = Socket(negotiated)
        val client = GatewayClient("ws://replay.invalid", socket, navigationProposals = true, maxRetries = 0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val bridge = GatewayBridge(client, scope)
        try {
            client.connect()
            val slot = bridge.newReplySlot(turn, turn)
            socket.listener.onText(socket, raw)
            withTimeout(1_000L) { slot.await() }
        } finally {
            bridge.close()
            scope.cancel()
            client.disconnect()
        }
    }

    private class Output : TtsOutput {
        override val speaking = MutableStateFlow(false)
        override fun speak(turnId: String, text: String) {
            assertFalse("已启动导航" in text, "A model promise reached the user")
        }
        override fun play(turnId: String, reply: AudioReply) = error("Unexpected audio")
        override fun playStream(turnId: String, reply: StreamingAudioReply, onComplete: (AudioStreamEnd) -> Unit) =
            error("Unexpected stream")
        override fun playRealtimeStream(token: RealtimePlaybackToken, reply: StreamingAudioReply,
            onComplete: (AudioStreamEnd) -> Unit) = error("Unexpected realtime stream")
        override fun stop(reason: PlaybackInterruptionReason) = Unit
    }

    private inner class Device(
        private val case: String,
        private val variant: String,
        private val response: String? = null,
    ) : AutoCloseable {
        private val turn = "$case-$variant"
        private val main = ReplayClock()
        private val existing = MapStart("on-road", "prior-plan", "existing-path")
        private val onRoad = case in setOf("X01", "X02") || variant == "unsupported-replacement"
        private val journal = object : MapStartJournal {
            var value = if (onRoad) PendingMapStart("original", existing) else null
            override fun read() = value
            override fun write(value: PendingMapStart?): Boolean {
                this.value = value
                return true
            }
        }
        private val addresses = SavedNavigationPlaceStore(object : SavedNavigationPlaceStore.Storage {
            private val records = mutableMapOf<String, String>()
            override fun read(key: String) = records[key]
            override fun write(key: String, value: String?) {
                if (value == null) records.remove(key)
                else records[key] = if (variant == "unknown-crs") value.replace("true", "\"unknown\"") else value
            }
        }).apply {
            if (case == "A02" && variant != "missing") {
                save("demo", SavedPlaceKind.HOME, SavedNavigationPlace(NavigationTarget("住所", 2.0, 3.0), true))
                save("demo", SavedPlaceKind.WORK, SavedNavigationPlace(NavigationTarget("单位", 3.0, 4.0)))
            }
        }
        private val saved = SavedNavigationPlaces(addresses) { "demo" }
        private val map = if (case == "A08" && variant == "map") AlternateMap() else CountingMap()
        private val uris = mutableListOf<String>()
        private var exits = 0
        private var conversions = 0
        private var display: NavigationPanel? = null
        private var launch: TripOperation? = null
        private var receipt: NavigationActionResult? = null
        private var review: String? = null
        private var feedback = ""
        private var rejectedSnapshot = false
        private val operations = ArrayDeque<TripOperation>()
        private val reads = mutableListOf<Map<String, Any?>>()
        private var state = NavigationRuntimeUi()
        private var runtime = newRuntime()
        private fun newRuntime() = NavigationRuntime(
            main, { true }, { emit -> map.apply { listener = emit } }, "synthetic",
            { NavigationTarget("起点", 1.0, 1.0) }, {}, { state = it }, { null }, journal,
        ).apply {
            enableUnifiedNavigation { PreparedNavigationUri { uris.add(it) } }
            if (variant != "confirm-uri") enableEmbedded()
        }
        private val input = NavigationInputController(
            publish = { display = it }, dispatch = operations::addLast, savedPlace = saved::snapshot,
            now = main::elapsedMs, activeTrip = { runtime.activeTrip() },
            stopNavigation = { runtime.stopTrip(it) }, exitDialogue = { exits++ },
        )
        private val handler = NavigationDispatch(
            input, saved::snapshot, { runtime.activeTrip() }, { runtime.embeddedAvailable },
            convertGps = { runtime.convertGps(it) },
            plan = { request ->
                val answer = CompletableDeferred<List<MapRoute>?>()
                runtime.planTrip(request) { answer.complete(it) }
                withTimeout(1000) { answer.await() }
            },
            query = ::verify,
            effects = NavigationEffects({ id, trip, plan, path, valid ->
                runtime.dispatchStart(id, trip, plan, path, valid).also { receipt = it }
            }, main::elapsedMs),
            feedback = { feedback = it }, now = main::elapsedMs,
        )

        private suspend fun verify(args: Map<String, Any?>): JsonObject {
            reads += args
            assertFalse(args.keys.any { it in setOf("latitude", "longitude", "point", "coordinates") })
            if (response == null) {
                // This controlled approval port is used only outside the evidence/refinement matrix.
                assertEquals("REVALIDATE", args["action"])
                assertTrue((args["evidenceRefs"] as List<*>).isNotEmpty())
                return JsonObject().apply {
                    addProperty("status", "VALID")
                    add("evidenceRefs", GsonBuilder().create().toJsonTree(args["evidenceRefs"]))
                }
            }
            assertEquals(1, reads.size)
            val client = GatewayClient("ws://replay.invalid", Socket(true, response),
                navigationProposals = true, maxRetries = 0)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val bridge = GatewayBridge(client, scope)
            try {
                client.connect()
                return checkNotNull(withTimeout(1500) { bridge.navigationQuery(args) }).payload.also {
                    review = it["status"].asString
                }
            } finally {
                bridge.close()
                scope.cancel()
                client.disconnect()
            }
        }

        private fun present() = display?.let(input::presented)

        private fun answer(text: String, id: String = "answer-$text") {
            input.capture(id)
            input.adopt(AdoptedTurn(id, text))
            present()
        }

        private fun drain() = runBlocking {
            var count = 0
            while (operations.isNotEmpty()) {
                check(++count <= 6) { "Operation loop" }
                val op = operations.removeFirst()
                if (op.effect is TripEffect.Start) {
                    assertNull(launch, "More than one authorization")
                    launch = op
                }
                val attempt = if (case == "A03" && op.effect is TripEffect.Start) invalidate(op) else op
                if (attempt != op) {
                    assertNull(input.contextFor(attempt))
                    rejectedSnapshot = true
                }
                handler.dispatch(attempt)
                // Redelivery to the same coordinator must never authorize a second external call.
                if (attempt.effect is TripEffect.Start) handler.dispatch(attempt)
                present()
            }
            main.drain()
        }

        /** Invalid data at the effect boundary still carries the original operation id. */
        private fun invalidate(op: TripOperation): TripOperation = when (variant) {
            "web" -> op.copy(plan = op.plan!!.copy(id = "web-preview", executable = false))
            "expired" -> op.also { main.advanceTo(op.plan!!.expiresAtMs) }
            "changed-path" -> op.copy(pathId = "different")
            "lost-constraint" -> op.copy(trip = op.trip.copy(requirements = setOf(Routing.AVOID_HIGHWAYS)))
            "added-stop" -> {
                val extra = op.trip.stops.first().copy(id = "extra")
                op.copy(trip = op.trip.copy(stops = listOf(extra) + op.trip.stops))
            }
            else -> error("Unexpected start $variant")
        }

        private fun dispatchReply(turn: String, reply: Reply) {
            val dispatcher = ResponseDispatcher(
                output = Output(), business = BusinessHandler { error("Escaped to legacy business") },
                isCurrentRecord = { it == turn }, onRecognized = {}, onReplyText = {}, adoptedInput = input,
            )
            dispatcher.dispatchCloud(turn, reply)
            display?.let(input::presented)
        }

        /** The reference-only second turn starts from an already displayed local selection. */
        private fun seedSelection() {
            val choices = listOf("A", "B", "C").mapIndexed { i, id ->
                """{"id":"$id","name":"样例$id","point":{"lat":${i+1},"lon":3,"crs":"GCJ02"},"evidenceRef":"e$id"}"""
            }.joinToString(",")
            val seed = """{"type":"reply","payload":{"kind":"navigation","segmentId":"seed","navigationProposal":{
                "turnId":"seed","base":null,"kind":"RESOLVED","purpose":"NAVIGATE","preferences":[],"requirements":[],
                "queryRef":"seed","stops":[{"stopId":"station","candidates":[$choices]}]}}}"""
            input.capture("seed", "导航到样例")
            dispatchReply("seed", decode(seed, "seed", true))
            assertEquals(listOf("A", "B", "C"), display!!.options.map { it.first })
            assertEquals(1, display!!.identity.ver)
            assertEquals(0, map.starts + uris.size)
        }

        fun rollback() {
            val prior = requireNotNull(runtime.activeTrip())
            seedSelection()
            val old = requireNotNull(display)
            input.capture("late")
            input.connectionLost()
            assertNull(input.current)
            input.adopt(AdoptedTurn("late", "第二个"))
            input.click(old, old.options[1].first)
            val text = """{"type":"reply","payload":{"kind":"text","segmentId":"fallback","text":"请在设备上确认"}}"""
            input.capture("fallback", "导航到样例")
            dispatchReply("fallback", decode(text, "fallback", false))
            map.listener(NavigationMapEvent.Started(existing.copy(tripId = "obsolete")))
            map.listener(NavigationMapEvent.Started(existing))
            drain()
            assertNull(input.current)
            assertTrue(reads.isEmpty())
            assertEquals(prior, runtime.activeTrip())
            assertEquals(0, map.starts + uris.size + map.stops.size)
        }

        private fun checkProposal(reply: ProposalReply) {
            val body = reply.frame.payload["navigationProposal"].asJsonObject
            if (case == "A02" && variant in setOf("missing", "unknown-crs")) {
                assertNull(saved.snapshot("home"))
                assertNull(input.current)
                assertTrue(operations.isEmpty())
                return
            }
            val task = checkNotNull(input.current)
            assertEquals(task.key, display!!.identity)
            assertEquals(1, task.key.ver)
            val trip = task.context.trip
            assertEquals(body["purpose"].asString, trip.purpose.name)
            assertEquals(body["requirements"].asJsonArray.map { it.asString }, trip.requirements.map { it.name })
            if (case != "A02" || variant == "mixed") {
                assertEquals(body["stops"].asJsonArray.map { it.asJsonObject["stopId"].asString },
                    trip.stops.map { it.id })
            }
            val names = trip.stops.flatMap { stop -> stop.choices.map { it.name } }
            val expectedNames = when (case) {
                "G01" -> listOf("上海虹桥国际机场T2航站楼")
                "G02" -> listOf("三亚凤凰国际机场")
                "G03" -> listOf("星巴克(北京三里屯店)", "星巴克(北京西单店)")
                "G04" -> listOf("北京静交超级充电站")
                "G05", "G05-P" -> listOf("上海虹桥站", "静安寺", "外滩")
                "G05-M" -> listOf("上海虹桥站", "外滩")
                "G06", "G07", "G08" -> listOf("地点A", "地点B", "地点C")
                "G09" -> listOf("上海天气博物馆")
                "G10" -> emptyList()
                "A02" -> if (variant == "mixed") listOf("家庭地址", "公司地址") else listOf("家庭地址")
                else -> null
            }
            if (expectedNames != null) assertEquals(expectedNames, names)
            assertEquals(when (case) {
                "G05" -> Step.CONFIRM_TRIP
                "G05-P" -> Step.CONFIRM_PREVIEW
                "G10", "G05-M" -> Step.NEED_STOP
                "A02" -> if (variant == "mixed") Step.CONFIRM_TRIP else Step.PREPARING
                else -> Step.CHOOSE_STOP
            }, task.context.step)
        }

        private fun staleSelection() {
            val old = requireNotNull(display)
            input.capture("late")
            if (variant == "changed-list") {
                input.click(old, old.options.first().first)
                drain()
                assertEquals(Step.ROUTES, display?.step)
                assertNull(input.current!!.context.pathId)
            } else {
                input.connectionLost()
                seedSelection()
            }
            val before = requireNotNull(input.current)
            if (variant == "stale-click") input.click(old, old.options[1].first)
            else input.adopt(AdoptedTurn("late", "第二个"))
            assertSame(before, input.current)
            assertTrue(operations.isEmpty())
        }

        private fun forged(raw: String) {
            val envelope = JsonParser.parseString(raw).asJsonObject
            val forged = JsonParser.parseString("""{"domain":"navigation","intent":"navigate","source":"navigation.dialog"}""")
            envelope["payload"].asJsonObject.add("intent", forged)
            assertThrows(GatewayException::class.java) { decode(envelope.toString(), turn, true) }
        }

        private fun race(reply: Reply) {
            val old = requireNotNull(display)
            input.capture("confirm")
            if (variant == "cancel-late") {
                input.click(old, null)
                assertNull(input.current)
            } else if (variant == "click-first") input.click(old, old.options.single().first)
            input.adopt(AdoptedTurn("confirm", "去这里"))
            if (variant == "voice-first") input.click(old, old.options.single().first)
            dispatchReply(turn, reply)
            if (variant == "cancel-late") assertNull(input.current)
            else assertEquals(1, operations.size)
        }

        private fun refine() {
            val original = input.current!!.context.trip
            val missing = original.stops[1]
            assertTrue(missing.choices.isEmpty())
            assertEquals(missing.id, display?.target)
            answer("静安寺", "review")
            drain()
            assertEquals("REFINE", reads.single()["action"])
            assertEquals(listOf(missing.id), reads.single()["stopIds"])
            assertEquals("静安寺", reads.single()["refinement"])
            val trip = input.current!!.context.trip
            assertEquals(original.stops.first(), trip.stops.first())
            assertEquals(original.stops.last(), trip.stops.last())
            assertEquals(original.stops.map { it.id }, trip.stops.map { it.id })
            assertEquals(listOf("上海虹桥站", "静安寺", "外滩"), trip.stops.map { it.selected?.name })
            assertEquals(original.requirements, trip.requirements)
            assertEquals(Step.CONFIRM_TRIP, display?.step)
        }

        private fun interact(reply: Reply, raw: String) {
            when (case) {
                "G01", "G09" -> when (variant) {
                    "confirm-sdk", "confirm-uri" -> {
                        assertTrue(display!!.prompt.contains("去这里"))
                        answer("去这里")
                    }
                    "forged-navigate" -> forged(raw)
                    else -> Unit
                }
                "G03" -> {
                    answer("第二个")
                    assertEquals(Step.DETAILS, display?.step)
                    assertEquals("星巴克(北京西单店)", input.current!!.context.trip.stops.single().selected?.name)
                }
                "G05" -> when (variant) {
                    "click" -> input.click(display!!, requireNotNull(display!!.confirm))
                    "soft-only" -> answer("确认导航")
                    else -> Unit
                }
                "G05-P" -> {
                    answer("确认预览")
                    drain()
                    assertEquals(Step.ROUTES, display?.step)
                    answer("第二条")
                    assertEquals("other-road", input.current!!.context.pathId)
                }
                "G05-M" -> refine()
                "G06" -> when (variant) {
                    "stream" -> {
                        forged(raw)
                        answer("第二个")
                    }
                    "click" -> input.click(display!!, display!!.options[1].first)
                    "search" -> {
                        answer("第二个")
                        assertEquals(Step.DETAILS, display?.step)
                        assertEquals("地点B", input.current!!.context.trip.stops.single().selected?.name)
                    }
                    else -> Unit
                }
                "G07" -> staleSelection()
                "G08" -> when (variant) {
                    "translation" -> answer("翻译第二个怎么说")
                    "stream" -> answer("不要去第二个")
                    else -> Unit
                }
                "A01" -> race(reply)
                "A02" -> if (variant == "mixed") answer("确认导航")
                "A03" -> {
                    if (onRoad) {
                        answer("第一个")
                        assertEquals(Step.CONFIRM_TRIP, display?.step)
                        answer("确认导航")
                    } else answer("去这里")
                }
                "A04", "A05" -> answer("去这里", "review")
                "A08" -> if (variant == "button") {
                    val rendered = requireNotNull(display)
                    // A separate physical key adapter consumes the same displayed identity.
                    val key: () -> String = { input.click(rendered, rendered.options.single().first) }
                    key()
                    key()
                } else answer("去这里")
            }
        }

        private fun recover() {
            val start = requireNotNull(map.start)
            assertEquals(NavigationActionStatus.UNKNOWN, state.lastStart?.status)
            runtime.stopTrip(requireNotNull(runtime.activeTrip()))
            assertTrue(map.stops.isEmpty())
            val trip = map.request!!.trip
            assertFalse(runtime.dispatchStart("second", trip, null, null) { true }.accepted)
            runtime.close()
            runtime = newRuntime()
            assertEquals(start, state.snapshot.starting)
            assertFalse(runtime.dispatchStart("third", trip, null, null) { true }.accepted)
            when (variant) {
                "late" -> repeat(2) { map.listener(NavigationMapEvent.Started(start)) }
                "failure" -> {
                    map.listener(NavigationMapEvent.StartFailed(start))
                    map.listener(NavigationMapEvent.Started(start))
                }
                "foreign" -> map.listener(NavigationMapEvent.Started(start.copy(tripId = "foreign")))
                "unknown" -> runtime.reconcile()
                else -> error("Unknown recovery variant")
            }
            main.drain()
            assertEquals(1, map.starts)
            if (variant == "late") {
                assertEquals(MapTripIdentity(start.tripId, 1, start.pathId), map.stops.single().second)
            } else assertTrue(map.stops.isEmpty())
        }
        fun replay(raw: String, manifest: JsonObject): List<Map<String, Any?>> {
            val negotiated = manifest["protocol"].asString == "navigation_proposal_v1"
            if (onRoad) assertNotNull(runtime.activeTrip())
            if (case in setOf("X01", "X02") ||
                case in setOf("G06", "G08") && variant in setOf("voice", "text")) seedSelection()
            val prior = input.current
            val text = utterance(case, variant)
            input.capture(turn, text.takeIf { variant == "text" })
            if (variant != "text") input.transcript(turn, text)
            val reply = decode(raw, turn, negotiated)
            if (reply.asrText.isNotBlank()) assertEquals(text, reply.asrText)
            dispatchReply(turn, reply)
            if (reply is ProposalReply) checkProposal(reply)
            val initial = input.current
            val choices = initial?.context?.trip?.stops?.singleOrNull()?.choices?.map { it.id }
                ?: prior?.context?.trip?.stops?.singleOrNull()?.choices?.map { it.id }
            assertEquals(0, map.starts + uris.size, "Cannot open a map before an admitted operation")
            interact(reply, raw)
            drain()
            if (response != null) assertEquals(1, reads.size)
            val firstReceipt = state.lastStart?.status
            if (case == "A04") recover()
            if (case == "A02") {
                assertTrue(reads.isEmpty(), "Saved coordinates cannot leave the device")
                assertEquals(if (variant in setOf("missing", "unknown-crs")) 0 else 1, conversions)
            }
            if (case == "G08") assertSame(prior ?: initial, input.current)
            if (case == "X01" || case == "X02") {
                when {
                    case == "X02" -> {
                        assertNotNull(prior)
                        assertNull(input.current, "Dialogue exit must retire the pending selection")
                        assertEquals(existing.tripId, state.snapshot.active?.identity?.tripId)
                        assertTrue(map.stops.isEmpty())
                    }
                    variant == "voice" -> assertNull(input.current)
                    else -> assertSame(prior, input.current)
                }
                assertEquals(if (case == "X02") 1 else 0, exits)
            }
            if (variant == "soft-only") assertTrue(feedback.contains("高速"))
            if (variant == "unsupported-replacement") assertEquals(existing.tripId, state.snapshot.active?.identity?.tripId)
            if (case == "A03" && !onRoad) {
                assertNotNull(launch)
                assertNull(receipt)
            }
            val started = launch
            val identity = started?.identity ?: input.current?.key ?: initial?.key ?: prior?.key
            val subject = started?.trip?.stops?.last()?.selectedId ?: choices?.singleOrNull()
            if (map.starts + uris.size > 0) {
                assertNotNull(started)
                assertEquals(1, map.starts + uris.size)
                assertEquals(started!!.effect.operationId, receipt?.operationId)
                if (case == "G06") {
                    assertEquals(choices!![1], subject)
                    assertTrue(started.trip.stops.single().selected!!.name.endsWith("B"))
                }
                if (map.starts > 0) {
                    val planned = requireNotNull(map.request)
                    val invoked = requireNotNull(map.start)
                    assertEquals(planned.id, invoked.planId)
                    assertEquals(started.pathId, invoked.pathId)
                    assertEquals(started.trip.stops.map { it.selected!!.name },
                        (planned.trip.waypoints + planned.trip.destination).map { it.name })
                } else {
                    assertTrue(uris.single().startsWith("androidamap://navi?"))
                    assertTrue(java.net.URLDecoder.decode(uris.single(), Charsets.UTF_8)
                        .contains(started.trip.stops.single().selected!!.name))
                    assertNull(runtime.activeTrip())
                }
            }
            val records = mutableListOf<Map<String, Any?>>()
            fun record(event: String, result: String, stamp: TaskKey?, subjectId: String?,
                       operationId: String?, starts: Int, opens: Int, stops: Int) {
                records += mapOf(
                    "commit" to manifest["commit"], "framesSha256" to manifest["framesSha256"],
                    "caseId" to case, "variant" to variant, "turnId" to if (records.isEmpty()) turn else operationId,
                    "taskId" to stamp?.originRecordId, "revision" to (stamp?.ver ?: 0).toLong(), "operationId" to operationId,
                    "event" to event, "subjectId" to subjectId, "choiceIds" to choices,
                    "sourceCalls" to if (records.isEmpty()) manifest["sourceCalls"] else JsonObject(),
                    "sdkStarts" to starts, "uriOpens" to opens, "stopCalls" to stops, "receipt" to result,
                )
            }
            val invoked = map.starts + uris.size > 0
            if (invoked && map.stops.isNotEmpty()) {
                record("START", requireNotNull(firstReceipt).name, identity, subject,
                    receipt?.operationId, map.starts, uris.size, 0)
            } else if (invoked && reply is ProposalReply) {
                record("PRESENTED", "WAITING", requireNotNull(initial).key, choices?.singleOrNull(),
                    null, 0, 0, 0)
            }
            when {
                map.stops.isNotEmpty() -> {
                    val stop = map.stops.single()
                    assertEquals(if (invoked) map.start!!.tripId else existing.tripId, stop.second.tripId)
                    record("STOP", "STOP_REQUESTED", identity, if (invoked) subject else stop.second.tripId,
                        stop.first, 0, 0, map.stops.size)
                }
                invoked -> record("START", requireNotNull(state.lastStart).status.name, identity, subject,
                    receipt?.operationId, map.starts, uris.size, 0)
                exits > 0 -> record("EXITED", "EXITED", identity, subject, null, 0, 0, 0)
                prior != null && input.current == null -> record("CANCELLED", "CANCELLED", identity, subject, null, 0, 0, 0)
                !negotiated && case == "A07" -> {
                    assertNull(input.current)
                    assertTrue(reply is TextReply && reply.text.isNotBlank())
                    record("DEGRADED", "UNSUPPORTED", null, null, null, 0, 0, 0)
                }
                case == "A06" || case == "G07" || case == "G08" || variant == "forged-navigate" ||
                    display == null || display?.step == Step.BLOCKED || feedback.isNotEmpty() || rejectedSnapshot -> {
                    if (case == "A06") {
                        assertNull(input.current)
                        assertTrue(reply is TextReply && reply.text.isNotBlank())
                    }
                    record("REJECTED", "REJECTED", identity, subject, null, 0, 0, 0)
                }
                else -> {
                    assertEquals(input.current!!.key, display!!.identity)
                    record("PRESENTED", "WAITING", identity, subject, null, 0, 0, 0)
                }
            }
            if (response != null) {
                val last = records.removeLast()
                records += last + ("review" to requireNotNull(review)) + if (case == "G05-M") {
                    mapOf("additionalSourceCalls" to manifest["additionalSourceCalls"])
                } else emptyMap()
            }
            return records
        }

        override fun close() = runtime.close()

        private open inner class CountingMap : AndroidNavigationMap {
            lateinit var listener: (NavigationMapEvent) -> Unit
            var request: MapPlanRequest? = null
            var start: MapStart? = null
            var starts = 0
            val stops = mutableListOf<Pair<String, MapTripIdentity>>()
            override fun reconcile(start: MapStart) = if (start == existing)
                MapObservation.Active(MapTripIdentity(start.tripId, 1L, start.pathId))
                else MapObservation.Unknown

            override fun convertGps(point: NavigationTarget): NavigationTarget? {
                conversions++
                if (variant == "denied") return null
                if (variant == "changed") {
                    addresses.save("demo", SavedPlaceKind.HOME, SavedNavigationPlace(point, true))
                }
                return point.copy(latitude = point.latitude + 0.01, coordinateSystem = NavigationCoordinateSystem.GCJ02)
            }

            override fun plan(request: MapPlanRequest): Boolean {
                this.request = request
                val verified = if (case == "G05-P" || case == "G05" && variant == "click")
                    setOf(Routing.AVOID_HIGHWAYS) else emptySet()
                if (case == "G05" || case == "G05-P") assertEquals(setOf(Routing.AVOID_HIGHWAYS), request.requirements)
                val paths = if (case == "G05-P" || variant == "changed-list") listOf("road", "other-road")
                    else listOf("road")
                listener(NavigationMapEvent.Routes(request.id, paths.map { MapRoute(it, 500, 100, null, verified) }))
                return true
            }
            override fun start(request: MapStart, authorize: MapAuthorization): Boolean {
                if (!authorize()) return false
                start = request
                starts++
                if (case != "A04") repeat(2) { listener(NavigationMapEvent.Started(request)) }
                return true
            }
            override fun stop(operationId: String, identity: MapTripIdentity): Boolean {
                stops += operationId to identity
                return true
            }
            override fun search(operationId: String, identity: MapTripIdentity, category: MapAlongCategory) = false
            override fun setGuidanceMuted(muted: Boolean) = false
            override fun setGuidanceVolume(volume: Float) = false
            override fun applyView(action: MapViewAction) = false
            override fun createView(context: Context): View? = null
            override fun resumeView(view: View) = Unit
            override fun pauseView(view: View) = Unit
            override fun releaseView(view: View) = Unit
            override fun detachForRecovery() = Unit
            override fun close() = Unit
        }

        /** Unlike the synchronous provider, this implementation acknowledges after start returns. */
        private inner class AlternateMap : CountingMap() {
            override fun start(request: MapStart, authorize: MapAuthorization): Boolean {
                if (!authorize()) return false
                start = request
                starts++
                main.postDelayed({ listener(NavigationMapEvent.Started(request)) }, 50)
                return true
            }
        }
    }

    private class ReplayClock : NavigationDispatcher {
        private val pending = linkedMapOf<Runnable, Long>()
        private var now = 1L
        override fun elapsedMs() = now
        override fun isMainThread() = true
        override fun post(task: Runnable) = task.run()
        override fun postDelayed(task: Runnable, delayMs: Long) { pending[task] = now + delayMs }
        override fun removeCallbacks(task: Runnable) { pending.remove(task) }
        override fun clear() = pending.clear()
        fun advanceTo(at: Long) { now = at }
        fun drain() {
            while (pending.isNotEmpty()) {
                val next = pending.minBy { it.value }.key
                now = maxOf(now, pending.remove(next)!!)
                next.run()
            }
        }
    }

}
