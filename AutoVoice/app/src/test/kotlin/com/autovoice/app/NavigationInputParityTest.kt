package com.autovoice.app

import com.autovoice.app.navigation.*
import com.autovoice.voicebusiness.navigation.NavigationPanel
import com.autovoice.business.api.AdoptedTurn
import com.autovoice.common.GatewayProtocolSender
import com.autovoice.common.GatewayBridge
import com.autovoice.gatewayclient.*
import com.autovoice.navigation.*
import com.autovoice.protocol.navigation.NavigationWire
import com.autovoice.voicebusiness.navigation.NavigationOperation
import com.autovoice.voicecore.*
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class NavigationInputParityTest {
    @Test fun delayedContextReadUsesThePanelAtInputEvenAfterSelection() = with(Fixture()) {
        val shown = offer()
        inputs.capture("frozen")
        inputs.click(shown, "B")
        assertNull(inputs.summary())
        val coordinator = com.autovoice.voicebusiness.ContextCoordinator(listOf(
            com.autovoice.business.api.BusinessContextProvider(inputs::capturedSummary)))
        val snapshot = coordinator.freeze("frozen")
        assertEquals("navigation", snapshot["focus"])
        val domains = snapshot["domains"] as Map<*, *>
        assertEquals(mapOf("status" to "PLANNING", "expectation" to "CHOOSE_STOP"), domains["navigation"])
        assertNull(coordinator.freeze("unknown")["focus"])
    }

    @Test fun aWakeWordOrRepeatUsesOnlyThePresentedListWithoutRequerying() = with(Fixture()) {
        val shown = offer()
        inputs.capture("repeat", "有哪些候选？")
        assertEquals(shown.prompt, inputs.adopt(AdoptedTurn("repeat", "")))
        respond("你好麦麦", "wake")
        assertSame(shown, panel)
        assertTrue(effects.isEmpty())
        respond("就选第二个吧", "choice")
        assertEquals("B", effects.single().trip.stops.single().selectedId)
    }

    @Test fun interruptionSuspendsTheDrawnQuestionUntilExplicitValidatedResume() {
        for (command in listOf("上海天气怎么样", "打开空调")) with(Fixture()) {
            val old = offer()
            inputs.capture("late")
            inputs.capture("interrupt", command)
            val intent = if (command.contains("空调"))
                Intent("1.0", "climate", "apply", emptyMap(), 1.0, "local") else null
            assertNull(inputs.adopt(AdoptedTurn("interrupt", command, intent)))
            assertNull(panel)
            assertNull(inputs.summary())
            assertNotNull(inputs.current)
            inputs.click(old, "B")
            inputs.adopt(AdoptedTurn("late", "第二个"))
            respond("第二个")
            assertTrue(effects.isEmpty())
            respond("刚才那个示例选第二个", "resume")
            assertEquals("B", effects.single().trip.stops.single().selectedId)
        }
    }

    @Test fun resumingDoesNotExtendTheCandidateDeadlineOrApplyToAnotherTrip() {
        for (expired in listOf(false, true)) with(Fixture()) {
            offer()
            respond("查天气")
            time += 29_000
            respond("返回上一个任务", "resume")
            inputs.presented(requireNotNull(panel))
            respond("打开空调", "interrupt")
            inputs.capture("choose", "刚才那个示例选第二个")
            if (expired) time += 1_000 else active = "another-trip"
            val reply = inputs.adopt(AdoptedTurn("choose", ""))
            assertTrue(reply.orEmpty().contains("重新查询"))
            assertTrue(effects.isEmpty())
        }
    }

    @Test fun resumeNeedsFreshDisplayAndExitRevokesItWithoutStoppingTheTrip() = with(Fixture("active")) {
        val old = offer()
        respond("查天气")
        respond("返回上一个任务", "resume")
        val refreshed = requireNotNull(panel)
        assertNotSame(old, refreshed)
        inputs.presented(refreshed)
        inputs.click(old, "B")
        assertEquals(1, inputs.current!!.key.ver)
        inputs.capture("late")
        respond("退出对话", "exit")
        inputs.adopt(AdoptedTurn("late", "第二个"))
        inputs.click(refreshed, "B")
        assertNull(inputs.current)
        assertNull(panel)
        assertEquals(mapOf("status" to "ACTIVE"), inputs.summary()?.facts)
        assertTrue(stopped.isEmpty())
        assertTrue(effects.isEmpty())
    }

    @Test fun reconnectInvalidatesLocalReplacementAuthorizationAndAllowsANewRequest() {
        var panel: NavigationPanel? = null
        val controller = NavigationInputController({ panel = it }, { error("stale replacement") },
            savedPlace = { Place(it, "家庭地址", Point(2.0, 3.0, Crs.WGS84), savedVersion = "version") },
            activeTrip = { "active" })
        fun request(id: String) {
            controller.capture(id, "导航回家")
            controller.adopt(AdoptedTurn(id, "", cloud = false))
        }
        request("request")
        val old = requireNotNull(panel)
        controller.presented(old)
        controller.capture("confirm", "确认")
        controller.connectionLost()
        controller.adopt(AdoptedTurn("confirm", ""))
        controller.click(old, old.confirm)
        assertNull(controller.current)
        request("new")
        assertEquals(Step.CONFIRM_TRIP, controller.current!!.context.step)
        assertNotEquals(old.identity, panel?.identity)
    }

    private class RecordingSocket : GatewaySocket, GatewaySocketTransport {
        lateinit var listener: GatewaySocketListener
        val frames = mutableListOf<JsonObject>()
        override fun open(url: String, listener: GatewaySocketListener): GatewaySocket {
            this.listener = listener
            return this
        }
        override fun send(text: String): Boolean {
            frames += JsonParser.parseString(text).asJsonObject
            if (frames.last()["type"].asString == "hello") {
                listener.onText(this, """{"type":"ready","payload":{"sessionId":"demo","capabilities":["navigation_proposal_v1","text_recognition_v1"]}}""")
            }
            return true
        }
        override fun send(bytes: ByteArray) = true
        override fun close(code: Int, reason: String) = true
        override fun cancel() {}
    }

    @Test fun unsolicitedReadyCannotEnableAnUnadvertisedProposal() = runBlocking {
        val socket = RecordingSocket()
        val client = GatewayClient("ws://test", socket)
        client.connect()
        assertFalse(client.supportsCapability("navigation_proposal_v1"))
        GatewayProtocolSender(client).audioStart("demo", "segment", "turn")
        assertFalse(socket.frames.last()["payload"].asJsonObject.has("taskDialogVersion"))
        client.disconnect()
    }

    @Test fun negotiatedAudioAndTextSendTheSameFrozenContextIncludingExplicitNull() = runBlocking {
        val socket = RecordingSocket()
        val client = GatewayClient("ws://test", socket, navigationProposals = true)
        client.connect()
        val f = Fixture()
        val sender = GatewayProtocolSender(client, captureNavigation = f.inputs::wireContext)
        sender.audioStart("demo", "seg", "first")
        val first = socket.frames.last()["payload"].asJsonObject
        assertFalse(first.has("taskDialogVersion"))
        assertTrue(first["navigationContext"].asJsonObject["base"].isJsonNull)
        f.offer()
        val frozen = sender.capture("voice")
        sender.textRequest("demo", "text", "text", "seg2", "第二个", "zh-CN")
        f.respond("不用导航了", "cancel")
        sender.audioStart("demo", "seg3", "voice", proposal = frozen)
        val audio = socket.frames.last()["payload"].asJsonObject["navigationContext"].asJsonObject
        val text = socket.frames[2]["payload"].asJsonObject["navigationContext"].asJsonObject
        assertEquals(audio["base"], text["base"])
        assertEquals(1L, audio["base"].asJsonObject["revision"].asLong)
        assertEquals(audio["expectationId"], text["expectationId"])
        client.disconnect()
    }

    @Test fun ordinaryAndStreamEndAreAdoptableOnlyAfterValidationAndDiscardEarlyAudio() = runBlocking {
        val socket = RecordingSocket()
        val client = GatewayClient("ws://test", socket, navigationProposals = true)
        client.connect()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val bridge = GatewayBridge(client, scope)
        try {
            for (stream in listOf(false, true)) {
                val slot = bridge.newReplySlot("seg", "offer")
                if (stream) {
                    socket.listener.onText(socket, """{"type":"audio_reply_start","payload":{"segmentId":"seg","sampleRate":16000,"channels":1,"encoding":"pcm_s16le","mime":"audio/pcm"}}""")
                    socket.listener.onBinary(socket, ByteArray(24000))
                    assertFalse(slot.isCompleted)
                }
                val frame = proposal(stream = stream)
                socket.listener.onText(socket, """{"type":"${frame.type}","payload":${frame.payload}}""")
                val adopted = withTimeout(1000) { slot.await() } as ProposalReply
                assertEquals(frame, adopted.frame)
                bridge.clearReplySlot(slot)
            }
            val slot = bridge.newReplySlot("seg", "offer")
            val mixed = proposal().payload.apply { add("intent", JsonObject()) }
            socket.listener.onText(socket, """{"type":"reply","payload":$mixed}""")
            assertTrue(runCatching { withTimeout(1000) { slot.await() } }.exceptionOrNull() is GatewayException)
        } finally {
            bridge.close()
            scope.cancel()
            client.disconnect()
        }
    }

    @Test fun readOnlyQueryMustMatchSessionOperationActionReferenceAndEvidence() = runBlocking {
        val socket = RecordingSocket()
        val client = GatewayClient("ws://test", socket, navigationProposals = true)
        client.connect()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val bridge = GatewayBridge(client, scope)
        try {
            val context = NavigationWire.Reference("turn", NavigationWire.Base("task", 2, "interaction"), "expect")
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                bridge.navigationQuery(mapOf("navigationContext" to context, "operationId" to "op",
                    "queryRef" to "query", "action" to "REVALIDATE", "stopIds" to listOf("shop"),
                    "candidateIds" to listOf("B"), "evidenceRefs" to listOf("eB")))
            }
            val request = socket.frames.last()["payload"].asJsonObject
            assertEquals("demo", request["sessionId"].asString)
            val result = request.deepCopy().apply {
                remove("stopIds")
                remove("candidateIds")
                addProperty("status", "VALID")
            }
            for (field in listOf("sessionId", "operationId", "queryRef")) {
                val other = result.deepCopy().apply { addProperty(field, "other") }
                socket.listener.onText(socket, """{"type":"navigation_query_result","payload":$other}""")
                yield()
                assertFalse(pending.isCompleted)
            }
            socket.listener.onText(socket, """{"type":"navigation_query_result","payload":$result}""")
            assertEquals(result, withTimeout(1000) { pending.await() }!!.payload)
        } finally {
            bridge.close()
            scope.cancel()
            client.disconnect()
        }
    }

    @Test fun lateConfirmationAndMismatchedProposalCannotReplaceAVisibleTask() {
        var clock = 0L
        val effects = mutableListOf<NavigationOperation>()
        var latest: NavigationPanel? = null
        val input = NavigationInputController({ latest = it }, { effects += it }, now = { clock })
        input.capture("offer")
        input.adopt(AdoptedTurn("offer", "导航到示例", proposal = proposal()))
        val display = checkNotNull(latest)
        input.presented(display)
        input.capture("different")
        input.adopt(AdoptedTurn("different", "第二个", proposal = proposal("forged")))
        assertTrue(effects.isEmpty())
        clock = 31_000L
        input.click(display, "B")
        assertTrue(effects.isEmpty())
    }

    @Test fun cloudCannotEscalateSearchOrPreviewOrDropAnExplicitHardConstraint() {
        for (text in listOf("查找示例", "只看看示例的路线", "导航到示例，别走高速")) with(Fixture()) {
            inputs.capture("offer", text)
            inputs.adopt(AdoptedTurn("offer", "", proposal = proposal()))
            assertNull(inputs.current, text)
            assertTrue(effects.isEmpty())
        }
    }

    @Test fun aSubmittedStartReleasesOnlyItsOwnTask() = with(Fixture()) {
        offer()
        respond("第二个")
        val prepare = effects.single()
        inputs.complete(prepare, TripEvent.Prepared(prepare.effect.operationId, true))
        val start = effects.last()
        assertFalse(inputs.dispatched(start.copy(trip = start.trip.copy(purpose = Purpose.SEARCH))))
        assertTrue(inputs.dispatched(start))
        assertNull(inputs.current)
        offer()
        assertFalse(inputs.dispatched(start))
        assertEquals(1, inputs.current!!.key.ver)
    }

    private fun proposal(turn: String = "offer", purpose: String = "NAVIGATE", stream: Boolean = false): GatewayMessage {
        val candidates = listOf("A", "B", "C").joinToString(",") {
            """{"id":"$it","name":"示例$it","point":{"crs":"GCJ02","lat":2,"lon":3},"evidenceRef":"e$it"}"""
        }
        val payload = JsonParser.parseString("""{"segmentId":"seg","navigationProposal":{
            "turnId":"$turn","base":null,"purpose":"$purpose","queryRef":"q","kind":"RESOLVED",
            "preferences":[],"requirements":[],"stops":[{"stopId":"shop","candidates":[$candidates]}]}}""").asJsonObject
        if (!stream) payload.addProperty("kind", "navigation")
        return GatewayMessage(if (stream) "audio_reply_end" else "reply", payload)
    }

    private inner class Fixture(var active: String? = null, timerScope: CoroutineScope? = null) {
        var time = 20L
        val effects = mutableListOf<NavigationOperation>()
        val stopped = mutableListOf<String>()
        var exits = 0
        var externalStops = 0
        var panel: NavigationPanel? = null
        val inputs = NavigationInputController(
            publish = { panel = it }, dispatch = { effects += it }, activeTrip = { active },
            stopExternal = { externalStops++; "请求高德退出" },
            stopNavigation = { stopped += it; "停止" }, exitDialogue = { exits++ }, now = { time },
            timerScope = timerScope,
        )
        fun offer(purpose: String = "NAVIGATE", drawn: Boolean = true): NavigationPanel {
            inputs.capture("offer")
            val text = if (purpose == "SEARCH") "查找示例" else "导航到示例"
            inputs.adopt(AdoptedTurn("offer", text, proposal = proposal(purpose = purpose)))
            val display = checkNotNull(panel)
            if (drawn) inputs.presented(display)
            return display
        }
        fun respond(text: String, turn: String = "voice") {
            inputs.capture(turn)
            inputs.adopt(AdoptedTurn(turn, text))
        }
    }

    private fun multi(turn: String, missing: Boolean = false): GatewayMessage {
        val frame = proposal(turn)
        val body = frame.payload.getAsJsonObject("navigationProposal")
        val stops = body.getAsJsonArray("stops")
        val candidates = stops[0].asJsonObject.getAsJsonArray("candidates")
        stops.remove(0)
        for (i in 0..2) stops.add(JsonObject().apply {
            addProperty("stopId", "s$i")
            if (missing && i == 1) addProperty("missing", "中间站")
            else add("candidates", com.google.gson.JsonArray().apply { add(candidates[i]) })
        })
        body.getAsJsonArray("requirements").add("AVOID_HIGHWAYS")
        return frame
    }

    @Test fun explicitChatEntryLeavesMissingStopAvailableForTheNextPlace() = with(Fixture()) {
        inputs.capture("offer")
        inputs.adopt(AdoptedTurn("offer", "先去甲再去乙最后去丙", proposal = multi("offer", true)))
        val shown = requireNotNull(panel)
        inputs.presented(shown)
        assertEquals(Step.NEED_STOP, shown.step)
        val draft = inputs.current
        inputs.capture("voice")
        inputs.transcript("voice", "进入，闲聊模式！")
        val displayed = mutableListOf<String>()
        val spoken = mutableListOf<String>()
        val prompt = "请先完成或取消当前任务，再进入闲聊。"
        val dispatcher = com.autovoice.dm.ResponseDispatcher(
            output = com.autovoice.tts.createTtsOutput(
                synthesizer = com.autovoice.tts.TtsSynthesizer { _, _ -> null },
                cacheDir = null, driver = com.autovoice.tts.TtsPlaybackDriver { _, _ -> },
                scope = CoroutineScope(Dispatchers.Unconfined), isCurrentTurn = { true }, onEmptyOutput = {},
            ),
            business = com.autovoice.business.api.BusinessHandler { error("unexpected command") },
            isCurrentRecord = { true }, onRecognized = {}, onReplyText = displayed::add,
            speakDelegate = { _, text -> spoken += text }, adoptedInput = inputs,
        )
        dispatcher.dispatchCloud("voice", TextReply(prompt))
        assertEquals(listOf(prompt), displayed)
        assertEquals(listOf(prompt), spoken)
        inputs.capture("typed", "陪我聊会儿天")
        assertNull(inputs.adopt(AdoptedTurn("typed", "")))
        assertSame(draft, inputs.current)
        assertSame(shown, panel)
        assertTrue(effects.isEmpty())

        inputs.capture("place", "闲聊咖啡馆")
        inputs.adopt(AdoptedTurn("place", ""))
        assertEquals(TripEffect.ResolveStop("place", "s1", "闲聊咖啡馆"), effects.single().effect)
    }

    @Test fun aReplyToAMissingStopNeverReplacesTheRestOfTheItinerary() = with(Fixture()) {
        inputs.capture("offer")
        inputs.adopt(AdoptedTurn("offer", "先去甲再去乙最后去丙", proposal = multi("offer", true)))
        inputs.presented(requireNotNull(panel))
        val reference = inputs.wireContext("fill")
        val extra = proposal("fill")
        extra.payload.getAsJsonObject("navigationProposal").add("base", com.google.gson.Gson().toJsonTree(reference.base()))
        inputs.adopt(AdoptedTurn("fill", "静安寺", proposal = extra))
        val op = effects.single()
        assertEquals(TripEffect.ResolveStop("fill","s1","静安寺"), op.effect)
        assertEquals(listOf("s0","s1","s2"), op.trip.stops.map { it.id })
        assertEquals(setOf(Routing.AVOID_HIGHWAYS), op.trip.requirements)
        assertTrue(reference.expectationId().startsWith("refine-"))
    }

    @Test fun winningOfflineStopReachesExternalMapOnce() = with(Fixture()) {
        val stop = Intent("1.0", "navigation", "stop_navigation", emptyMap(), 1.0, "rule.nlu")
        for (word in listOf("关闭导航", "退出导航", "停止导航", "结束导航")) {
            inputs.capture(word)
            val turn = AdoptedTurn(word, word, stop, cloud = false)
            assertEquals("请求高德退出", inputs.adopt(turn))
            inputs.adopt(turn)
        }
        assertEquals(4, externalStops)
        assertTrue(stopped.isEmpty())
    }

    @Test fun onlyWinningLocalIntentCanStopWithoutATranscript() = with(Fixture()) {
        val stop = Intent("1.0", "navigation", "stop_navigation", emptyMap(), 1.0, "rule.nlu")
        inputs.capture("cloud")
        inputs.adopt(AdoptedTurn("cloud", "", stop, cloud = true))
        assertEquals(0, externalStops)
        inputs.capture("local")
        inputs.adopt(AdoptedTurn("local", "", stop, cloud = false))
        assertEquals(1, externalStops)
    }

    @Test fun externalStopRequiresExactUserWordsAndStableTarget() = with(Fixture()) {
        respond("关闭导航播报")
        respond("不要关闭导航")
        inputs.capture("changed")
        active = "new"
        inputs.adopt(AdoptedTurn("changed", "关闭导航"))
        inputs.capture("ended")
        active = null
        inputs.adopt(AdoptedTurn("ended", "退出导航"))
        assertEquals(0, externalStops)
        assertTrue(stopped.isEmpty())
    }

    @Test fun stopTargetsTheCapturedActiveTripEvenAfterDraftChanges() = with(Fixture()) {
        active = "old"
        val shown = offer()
        inputs.capture("stop")
        inputs.click(shown, null)
        inputs.adopt(AdoptedTurn("stop", "结束导航"))
        assertEquals(listOf("old"), stopped)
        inputs.capture("again")
        active = "different"
        inputs.adopt(AdoptedTurn("again", "结束导航"))
        assertEquals(listOf("old"), stopped)
    }

    @Test fun staleConfirmCannotAuthorizeAnotherTripDuringCapture() {
        var panel: NavigationPanel? = null
        var interrupt: (() -> Unit)? = null
        val operations = mutableListOf<NavigationOperation>()
        val inputs = NavigationInputController({ panel = it }, operations::add, now = {
            val event = interrupt
            interrupt = null
            event?.invoke()
            100L
        })
        fun show(id: String) {
            inputs.capture(id)
            inputs.adopt(AdoptedTurn(id, "先甲再乙再丙", proposal = multi(id)))
            inputs.presented(requireNotNull(panel))
        }
        show("first")
        val old = requireNotNull(panel)
        interrupt = {
            inputs.click(old, null)
            show("replacement")
        }
        inputs.click(old, requireNotNull(old.confirm))
        assertNotEquals(old.identity, inputs.current!!.key)
        assertEquals(Step.CONFIRM_TRIP, inputs.current!!.context.step)
        assertTrue(operations.isEmpty())
    }

    @Test fun savingADrawnCandidateNeverStartsNavigationOrConsumesANewerTask() = with(Fixture()) {
        val unseen = offer(drawn = false)
        assertNull(inputs.takeForAddressBook(unseen, "B"))
        inputs.presented(unseen)
        assertNull(inputs.takeForAddressBook(unseen, "missing"))
        assertEquals("B", inputs.takeForAddressBook(unseen, "B")?.id)
        assertNull(inputs.current)
        val next = offer()
        assertNull(inputs.takeForAddressBook(unseen, "B"))
        assertSame(next, panel)
        assertTrue(effects.isEmpty())
    }

    @Test fun adoptedSpeechTextAndTapUseOnlyTheDrawnOrderAndChooseBOnce() {
        for (source in listOf("voice", "text", "tap")) with(Fixture()) {
            val displayed = offer()
            assertTrue(displayed.prompt.contains("开始导航"))
            inputs.capture("late")
            when (source) {
                "voice" -> respond("第二个")
                "text" -> {
                    inputs.capture("text", "第二个")
                    inputs.adopt(AdoptedTurn("text", "第三个"))
                }
                else -> inputs.click(displayed, "B")
            }
            inputs.adopt(AdoptedTurn("late", "第三个"))
            inputs.click(displayed, "A")
            val prepare = effects.single()
            assertEquals(2, prepare.identity.ver)
            assertEquals("B", prepare.trip.stops.single().selectedId)
            assertTrue(prepare.effect is TripEffect.Prepare)
            inputs.complete(prepare, TripEvent.Prepared(prepare.effect.operationId, true))
            inputs.complete(prepare, TripEvent.Prepared(prepare.effect.operationId, true))
            assertEquals(1, effects.count { it.effect is TripEffect.Start })
        }
    }

    @Test fun staleUnseenNegatedQuotedAndTranslatedOrdinalsNeverAuthorize() = with(Fixture()) {
        val old = offer(drawn = false)
        inputs.capture("beforeDisplay")
        inputs.presented(old)
        inputs.adopt(AdoptedTurn("beforeDisplay", "第二个"))
        for ((index, text) in listOf("不要去第二个", "他说“第二个”", "翻译第二个", "第二个用英语怎么说", "好").withIndex()) {
            respond(text, "turn$index")
        }
        assertEquals(1, inputs.current!!.key.ver)
        inputs.capture("pending")
        inputs.connectionLost()
        inputs.adopt(AdoptedTurn("pending", "第二个"))
        inputs.click(old, "B")
        assertNull(inputs.current)
        assertTrue(effects.isEmpty())
    }

    @Test fun querySelectionShowsDetailsAndSeparateExitStopCancelDoNotInterfere() {
        with(Fixture()) {
            offer("SEARCH")
            respond("第二个")
            assertEquals(Step.DETAILS, inputs.current!!.context.step)
            assertTrue(effects.isEmpty())
        }
        with(Fixture("in-flight")) {
            offer()
            respond("结束导航")
            assertEquals(listOf("in-flight"), stopped)
            assertNotNull(inputs.current)
            respond("结束这次语音对话", "exit")
            assertEquals(1, exits)
            assertEquals(1, stopped.size)
            respond("不用导航了", "cancel")
            assertNull(inputs.current)
            assertEquals(1, stopped.size)
            assertTrue(effects.isEmpty())
        }
    }

    @Test fun legacyWaypointsCannotCreateATask() = with(Fixture()) {
        val slots = mapOf(
            "poiname" to SlotValue.StringValue("乙"), "lat" to SlotValue.Number(3.0),
            "lon" to SlotValue.Number(4.0), "navigationOperation" to SlotValue.StringValue("start_new"),
            "waypoints" to SlotValue.StringValue("""[{"poiname":"甲","lat":1,"lon":2}]"""),
        )
        val intent = Intent(schemaVersion = "1.0", domain = "navigation", intent = "navigate",
            slots = slots, source = "navigation.dialog", confidence = 1.0)
        for ((id, command) in listOf("fake" to intent.copy(source = "model"), "hard" to intent)) {
            inputs.capture(id)
            inputs.adopt(AdoptedTurn(id, "先去甲，再去乙" + if (id == "hard") "别走高速" else "", command))
            assertNull(inputs.current)
        }
        inputs.capture("old")
        inputs.adopt(AdoptedTurn("old", "先去甲，再去乙", intent))
        assertNull(inputs.current)
        assertTrue(effects.isEmpty())
    }

    @Test fun legacySingleTextAndSelectionCannotStart() = with(Fixture()) {
        val direct = Intent("1.0", "navigation", "navigate", mapOf(
            "poiname" to SlotValue.StringValue("示例站"), "lat" to SlotValue.Number(2.0),
            "lon" to SlotValue.Number(3.0),
        ), 1.0, "navigation.dialog")
        inputs.capture("old-text", "导航到示例站")
        inputs.adopt(AdoptedTurn("old-text", "", direct))
        assertNull(panel)
        assertTrue(effects.isEmpty())
        inputs.capture("bad")
        val stale = direct.copy(slots = direct.slots + ("navigationOperation" to SlotValue.StringValue("select")))
        inputs.adopt(AdoptedTurn("bad", "去这里", stale))
        assertTrue(effects.isEmpty())
    }

    @Test fun legacyChooseAndDraftCannotCreateTasks() {
        val point = """{"candidateId":"shop-b","poiname":"乙","lat":1,"lon":2}"""
        with(Fixture()) {
            val choose = Intent("1.0", "navigation", "choose_destination", mapOf(
                "query" to SlotValue.StringValue("乙"), "selectionId" to SlotValue.StringValue("selection"),
                "candidates" to SlotValue.StringValue("[$point]"),
            ), 1.0, "navigation.dialog")
            inputs.capture("search", "找乙")
            inputs.adopt(AdoptedTurn("search", "", choose))
            assertNull(panel)
            assertNull(inputs.current)
            assertTrue(effects.isEmpty())
        }
        val draft = Intent("1.0", "navigation", "draft_trip", mapOf(
            "stops" to SlotValue.StringValue("""[{"query":"乙","candidates":[$point]},{"query":"家","savedPlace":"home"}]"""),
        ), 1.0, "navigation.resolve.multi_stop")
        val inputs = NavigationInputController({}, { error("not confirmed") }, savedPlace = { ref ->
            Place(ref, "家庭地址", Point(2.0, 3.0, Crs.WGS84), savedVersion = "version")
        })
        inputs.capture("draft", "先去乙，再回家")
        inputs.adopt(AdoptedTurn("draft", "", draft))
        assertNull(inputs.current)
    }

    @Test fun `AC-RACE-8 out of range ordinal clarifies keeps candidates and advances ver`() = with(Fixture()) {
        val shown = offer()
        assertEquals(3, shown.options.size)
        val before = requireNotNull(inputs.current).key

        inputs.capture("voice", "第五个")
        val clarification = inputs.adopt(AdoptedTurn("voice", "第五个"))

        assertTrue(clarification!!.contains("3"))
        val refreshedTask = requireNotNull(inputs.current)
        assertEquals(before.sessionId, refreshedTask.key.sessionId)
        assertEquals(before.originRecordId, refreshedTask.key.originRecordId)
        assertEquals(before.ver + 1, refreshedTask.key.ver)
        assertEquals(Step.CHOOSE_STOP, refreshedTask.context.step)
        val refreshed = requireNotNull(panel)
        assertEquals(refreshedTask.key, refreshed.identity)
        assertEquals(shown.options.map { it.first }, refreshed.options.map { it.first })

        inputs.presented(refreshed)
        inputs.capture("pick", "第二个")
        inputs.adopt(AdoptedTurn("pick", "第二个"))
        assertTrue(requireNotNull(inputs.current).key.ver > refreshedTask.key.ver)
    }

    @Test
    fun `navigation waiting question survives the listen window then expires at its own deadline`() = runTest {
        val fixture = Fixture(timerScope = backgroundScope)
        val shown = fixture.offer()
        fixture.time = 10_000
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(shown.identity, fixture.panel?.identity)
        assertNotNull(fixture.inputs.current)

        fixture.time = 30_020
        advanceTimeBy(20_000)
        runCurrent()
        assertNull(fixture.panel)
        assertNull(fixture.inputs.current)
        assertTrue(fixture.effects.isEmpty())
    }

    private fun Fixture.receiveFinal(id: String, text: String) {
        inputs.transcript(id, text)
        inputs.adopt(AdoptedTurn(id, "", cloud = true))
    }

    @Test fun finalSelectionIsConsumedOnce() = with(Fixture()) {
        offer()
        inputs.capture("choice")
        receiveFinal("choice", "第二个")
        receiveFinal("choice", "第一个")
        assertEquals("B", effects.single().trip.stops.single().selectedId)
    }

    @Test fun finalConfirmationIsConsumedOnce() = with(Fixture()) {
        inputs.capture("trip")
        inputs.adopt(AdoptedTurn("trip", "先甲再乙再丙", proposal = multi("trip")))
        inputs.presented(requireNotNull(panel))
        assertEquals(Step.CONFIRM_TRIP, inputs.current!!.context.step)
        inputs.capture("confirm")
        receiveFinal("confirm", "确认导航")
        receiveFinal("confirm", "确认导航")
        assertTrue(effects.single().effect is TripEffect.Prepare)
    }

    @Test fun finalStopIsConsumedOnce() = with(Fixture("active")) {
        inputs.capture("stop")
        receiveFinal("stop", "结束导航")
        receiveFinal("stop", "结束导航")
        assertEquals(listOf("active"), stopped)
    }

    @Test fun retiredSpeechCannotDispatchAnyNavigationAction() {
        for (words in listOf("第二个", "确认导航", "结束导航")) with(Fixture("active")) {
            if (words == "确认导航") {
                inputs.capture("trip")
                inputs.adopt(AdoptedTurn("trip", "先甲再乙再丙", proposal = multi("trip")))
                inputs.presented(requireNotNull(panel))
            } else if (words == "第二个") offer()
            inputs.capture("old")
            inputs.connectionLost()
            receiveFinal("old", words)
            assertTrue(effects.isEmpty())
            assertTrue(stopped.isEmpty())
            assertEquals(0, externalStops)
        }
    }
}
