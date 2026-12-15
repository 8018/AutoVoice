package com.autovoice.app.navigation

import android.content.Context
import android.view.View
import com.autovoice.app.BuildConfig
import com.autovoice.business.BusinessHandler
import com.autovoice.common.GatewayBridge
import com.autovoice.gatewayclient.*
import com.autovoice.navigation.*
import com.autovoice.tts.*
import com.autovoice.voicebusiness.ResponseDispatcher
import com.autovoice.voicebusiness.navigation.*
import com.autovoice.voicebusiness.navigation.NavigationOperation as TripOperation
import com.autovoice.voicecore.*
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.HexFormat

/** The gateway-input subset is independent of the full frozen acceptance matrix. */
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
        assertTrue(BuildConfig.DEBUG && BuildConfig.NAVIGATION_PROPOSAL_TEST, "Enable the debug proposal test build")
        val root = Path.of(directory)
        val indexFile = Path.of(System.getenv("NAV_REPLAY_CASES") ?: "../../shared/navigation-replay-cases.json")
        val index = JsonParser.parseString(indexFile.toFile().readText()).asJsonObject
        val commit = System.getenv("NAV_REPLAY_COMMIT") ?: head()
        assertTrue(Regex("[0-9a-f]{40}").matches(commit), "Expected a full replay commit")
        val rows = index["cases"].asJsonArray.map { it.asJsonObject }
        val cases = rows.associateBy(::key)
        assertEquals(rows.size, cases.size, "Duplicate indexed cases")
        val inputs = index["gatewayInputs"].asJsonArray.map { it.asString }
        assertEquals(19, inputs.size, "Review frozen gateway subset before changing coverage")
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
                assertEquals(if (id.startsWith("omni/")) "legacy" else "navigation_proposal_v1",
                    manifest["protocol"].asString)
                assertEquals(sha256(raw), manifest["framesSha256"].asString, "$id/frames.jsonl digest")
                assertEquals(sha256(assertion), manifest["expectedSha256"].asString, "$id/expected.json digest")
                assertEquals(expected, JsonParser.parseString(assertion.decodeToString()))
                assertEquals(expected["sourceCalls"], manifest["sourceCalls"])
                val line = raw.decodeToString(throwOnInvalidSequence = true).removeSuffix("\n").removeSuffix("\r")
                assertTrue(line.isNotBlank() && '\n' !in line && '\r' !in line, "$id/frames.jsonl expected one final frame")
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
                val evidence = Device().use { it.replay(line, manifest) }
                val json = GsonBuilder().serializeNulls().create().toJson(evidence) + "\n"
                Files.write(effects, json.toByteArray(), StandardOpenOption.CREATE_NEW)
                assertTrue(Files.isRegularFile(effects), "$id missing Android adoption evidence")
                val result = JsonParser.parseString(Files.readAllLines(effects).single()).asJsonObject
                for (field in listOf("caseId", "variant", "receipt", "sdkStarts", "uriOpens", "stopCalls", "sourceCalls")) {
                    assertEquals(expected[field], result[field], "$id/effects.jsonl $field")
                }
            }
        }
    }

    /** Captured user input is independent of the gateway's reply or the expected effect. */
    private fun utterance(id: String): String = when (id) {
        "G01", "A07" -> "导航到上海虹桥机场T2航站楼"
        "G02" -> "导航到三亚凤凰国际机场"
        "G03" -> "找北京的星巴克"
        "G04" -> "找北京南站附近的充电站"
        "G05" -> "先去上海虹桥站，再去静安寺，最后到外滩，别走高速。"
        "G06" -> "第二个"
        "G08" -> "不要去第二个"
        "G09" -> "导航到上海天气博物馆"
        "G10" -> "导航到杭州新闻大厦"
        "X01" -> "不用导航了。"
        else -> error("Missing replay input for $id")
    }

    private class Socket(private val negotiated: Boolean) : GatewaySocket, GatewaySocketTransport {
        lateinit var listener: GatewaySocketListener
        override fun open(url: String, listener: GatewaySocketListener): GatewaySocket {
            this.listener = listener
            return this
        }
        override fun send(text: String): Boolean {
            val hello = JsonParser.parseString(text).asJsonObject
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

    private inner class Device : AutoCloseable {
        private val main = ReplayClock()
        private val map = CountingMap()
        private var uriOpens = 0
        private var stopRequests = 0
        private var display: NavigationPanel? = null
        private var launch: TripOperation? = null
        private var receipt: NavigationActionResult? = null
        private val runtime = NavigationRuntime(
            main, { true }, { emit -> map.apply { listener = emit } }, "synthetic",
            { NavigationTarget("起点", 1.0, 1.0) }, {}, {}, { null },
        ).apply {
            enableUnifiedNavigation { uriOpens++; true }
            enableEmbedded()
        }
        private val effects = NavigationEffects(runtime::dispatchStart, main::elapsedMs)
        private val input = NavigationInputController(
            publish = { display = it }, dispatch = ::dispatch, now = main::elapsedMs,
            activeTrip = { if (onRoad) "existing" else runtime.activeTrip() },
            stopNavigation = { stopRequests++; runtime.stopTrip(it) },
        )
        private var onRoad = false
        private val preparation = TripPreparation({ null }, { input.current?.identity == it },
            { error("Unexpected coordinate conversion") }, now = main::elapsedMs)

        private fun dispatch(op: TripOperation) {
            val snapshot = TripSnapshot(op.identity, op.trip, op.plan, op.pathId, op.replacing)
            val ready = preparation.prepareTrip(snapshot, null) as Preparation.Ready
            val id = op.effect.operationId
            when (op.effect) {
                is TripEffect.Prepare -> {
                    val request = MapPlanRequest("plan-$id", ready.trip, null, RoutePreference.DEFAULT)
                    runtime.planTrip(request) { routes ->
                        val plan = RoutePlan(request.id, checkNotNull(routes).map { it.id }, true, 60_000L)
                        assertTrue(preparation.bindSdkPlan(snapshot, ready, plan))
                        assertEquals(Admission.ACCEPTED, input.complete(op,
                            TripEvent.Prepared(id, true, ready.verified, main.elapsedMs(), plan)))
                    }
                }
                is TripEffect.Start -> {
                    launch = op
                    receipt = effects.dispatch(op, ready.trip) { preparation.valid(snapshot) }
                    assertTrue(input.dispatched(op))
                }
                else -> error("Unexpected operation in gateway subset")
            }
        }

        private fun dispatchReply(turn: String, reply: Reply) {
            val dispatcher = ResponseDispatcher(
                output = Output(), business = BusinessHandler { error("Escaped to legacy business") },
                isCurrentTurn = { it == turn }, onRecognized = {}, onReplyText = {}, adoptedInput = input,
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
            assertEquals(1L, display!!.identity.revision)
            assertEquals(0, map.starts + uriOpens)
        }

        fun replay(raw: String, manifest: JsonObject): Map<String, Any?> {
            val case = manifest["caseId"].asString
            val variant = manifest["variant"].asString
            val turn = "$case-$variant"
            val negotiated = manifest["protocol"].asString == "navigation_proposal_v1"
            onRoad = case == "X01"
            if (case in setOf("G06", "G08", "X01")) seedSelection()
            val prior = input.current
            val text = utterance(case)
            input.capture(turn, text.takeIf { variant == "text" })
            if (variant != "text") input.transcript(turn, text)
            val reply = decode(raw, turn, negotiated)
            if (reply.asrText.isNotBlank()) assertEquals(text, reply.asrText)
            dispatchReply(turn, reply)
            main.drain()
            val adopted = input.current
            val started = launch
            val identity = started?.identity ?: adopted?.identity ?: prior?.identity
            val (event, outcome) = when {
                started != null -> {
                    assertEquals(1, map.starts)
                    assertNotNull(runtime.activeTrip())
                    assertEquals(map.destination, started.trip.stops.single().selected!!.name)
                    assertEquals(prior!!.identity.taskId, started.identity.taskId)
                    assertEquals(3L, started.identity.revision)
                    assertEquals("B", started.trip.stops.single().selectedId)
                    assertEquals(started.effect.operationId, receipt?.operationId)
                    "START" to checkNotNull(receipt).status.name
                }
                prior != null && adopted == null -> "CANCELLED" to "CANCELLED"
                prior != null -> {
                    assertSame(prior, adopted)
                    "REJECTED" to "REJECTED"
                }
                !negotiated -> {
                    assertNull(adopted)
                    assertTrue(reply is TextReply && reply.text.isNotBlank())
                    "DEGRADED" to "UNSUPPORTED"
                }
                else -> {
                    assertTrue(reply is ProposalReply)
                    val task = checkNotNull(adopted)
                    assertEquals(task.identity, display!!.identity)
                    assertEquals(1L, task.identity.revision)
                    assertEquals(when (case) {
                        "G05" -> Step.CONFIRM_TRIP
                        "G10" -> Step.NEED_STOP
                        else -> Step.CHOOSE_STOP
                    }, task.context.step)
                    val body = (reply as ProposalReply).frame.payload["navigationProposal"].asJsonObject
                    assertEquals(body["purpose"].asString, task.context.trip.purpose.name)
                    assertEquals(body["requirements"].asJsonArray.map { it.asString },
                        task.context.trip.requirements.map { it.name })
                    assertEquals(body["stops"].asJsonArray.map { it.asJsonObject["stopId"].asString },
                        task.context.trip.stops.map { it.id })
                    val names = task.context.trip.stops.flatMap { stop -> stop.choices.map { it.name } }
                    val expectedNames = when (case) {
                        "G01" -> listOf("上海虹桥国际机场T2航站楼")
                        "G02" -> listOf("三亚凤凰国际机场")
                        "G03" -> listOf("星巴克(北京三里屯店)", "星巴克(北京西单店)")
                        "G04" -> listOf("北京静交超级充电站")
                        "G05" -> listOf("上海虹桥站", "静安寺", "外滩")
                        "G09" -> listOf("上海天气博物馆")
                        "G10" -> emptyList()
                        else -> error("Missing target assertions for $case")
                    }
                    assertEquals(expectedNames, names)
                    "PRESENTED" to "WAITING"
                }
            }
            assertEquals(0, stopRequests, "Cancelling a draft must leave an existing route active")
            return mapOf(
                "commit" to manifest["commit"], "framesSha256" to manifest["framesSha256"],
                "caseId" to case, "variant" to variant, "turnId" to turn, "taskId" to identity?.taskId,
                "revision" to (identity?.revision ?: 0L), "operationId" to receipt?.operationId,
                "event" to event, "subjectId" to (started?.trip?.stops?.single()?.selectedId
                    ?: display?.options?.singleOrNull()?.first),
                "sourceCalls" to manifest["sourceCalls"], "sdkStarts" to map.starts, "uriOpens" to uriOpens,
                "stopCalls" to map.stops, "receipt" to outcome,
            )
        }
        override fun close() = runtime.close()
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
        fun drain() {
            while (pending.isNotEmpty()) {
                val next = pending.minBy { it.value }.key
                now = pending.remove(next)!!
                next.run()
            }
        }
    }

    private class CountingMap : AndroidNavigationMap {
        lateinit var listener: (NavigationMapEvent) -> Unit
        lateinit var destination: String
        var starts = 0
        var stops = 0
        override fun plan(request: MapPlanRequest): Boolean {
            destination = request.trip.destination.name
            listener(NavigationMapEvent.Routes(request.id, listOf(MapRoute("road", 500, 100, null))))
            return true
        }
        override fun start(request: MapStart): Boolean {
            starts++
            listener(NavigationMapEvent.Started(request))
            return true
        }
        override fun stop(operationId: String, identity: MapTripIdentity): Boolean { stops++; return true }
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
}
