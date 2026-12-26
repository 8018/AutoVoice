package com.autovoice.app.navigation

import com.autovoice.voicebusiness.navigation.*
import com.autovoice.navigation.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class InTripEditingTest {
    private val base = NavigationTrip(NavigationTarget("家", 30.0, 110.0),
        listOf("学校","超市","加油站").mapIndexed { i, name -> NavigationTarget(name, 31.0 + i, 111.0) })
    private var active = "a"
    private var panel: NavigationPanel? = null
    private val sent = mutableListOf<NavigationTrip>()
    private var evidence = emptyList<EditEvidence>()
    private val previews = mutableListOf<(String?) -> Unit>()
    private var current = base
    private var time = 0L
    private val edit = InTripEditing({ active }, { current }, { panel = it },
        { _, _, done -> previews.add(done) },
        { _, trip, refs, _, ticket -> ticket.finish(true) { evidence = refs; sent.add(trip); "已提交" } }, now = { time })

    private fun say(text: String) = edit.accept(edit.capture(), text, null)

    private fun externalEditor() = InTripEditing({ active }, { current }, { panel = it },
        { _, _, done -> done("外部高德路线") },
        { _, trip, refs, _, ticket -> ticket.finish(true) { evidence = refs; sent.add(trip); "已提交" } },
        now = { time }, searchAlong = { _, _, _ -> error("外部地图不能调用应用内的沿途查找") },
        external = { true })

    private fun offer(vararg names: String) = Trip(Purpose.SEARCH,
        listOf(Stop("s", "万达", names.mapIndexed { index, name ->
            Place("p$index", name, Point(32.1 + index, 111.1, Crs.GCJ02), evidenceRef = "proof$index")
        })), queryRef = "q")

    @Test fun externalVoiceDeletionUsesOneConfirmationWithoutStoppingOrStartingAnSdkTrip() {
        val inputs = NavigationInputController({ panel = it }, { error("unexpected new trip") },
            editing = externalEditor(), supportsEdit = { true }, stopExternal = { error("stop") })
        inputs.capture("delete", "删除第一个途经点")
        val facts = requireNotNull(inputs.capturedSummary("delete")).facts
        assertEquals("ACTIVE", facts["status"])
        assertEquals("EXTERNAL_HANDOFF", facts["source"])
        assertEquals("3", facts["waypointCount"])
        inputs.adopt(com.autovoice.business.api.AdoptedTurn("delete", ""))
        val shown = requireNotNull(panel)
        assertTrue(sent.isEmpty())
        inputs.presented(shown)
        inputs.capture("confirm", "确认修改")
        inputs.adopt(com.autovoice.business.api.AdoptedTurn("confirm", ""))
        inputs.click(shown, shown.confirm)
        assertEquals(base.copy(waypoints = base.waypoints.drop(1)), sent.single())
        inputs.capture("oldStop", "结束导航")
        active = "new"
        assertEquals("导航行程已变更", inputs.adopt(com.autovoice.business.api.AdoptedTurn("oldStop", "")))
    }

    @Test fun legacyConnectionCannotTurnInsertionIntoANewDestination() {
        val controller = NavigationInputController({ panel = it }, { error("不应启动新行程") },
            activeTrip = { active }, editing = edit, supportsEdit = { false })
        for ((index, text) in listOf("在超市后面加万达", "超市之后再去万达", "换一家加油站").withIndex()) {
            val id = "legacy-$index"
            controller.capture(id, text)
            assertTrue(controller.adopt(com.autovoice.business.api.AdoptedTurn(id, text))!!.contains("不支持"))
            assertNull(controller.current)
            assertNull(panel)
        }
        assertFalse(InTripEditing.isEditRequest("午饭后去开会"))
    }

    @Test fun repeatedQuestionAndCompetingCloudLookupKeepTheRenderedCandidatesAndTheirEvidence() {
        val editor = externalEditor()
        val controller = NavigationInputController({ panel = it }, { error("unexpected new trip") },
            editing = editor, supportsEdit = { true })
        editor.accept(editor.capture(), "途经郑州东站", offer("郑州东站西广场", "郑州东站东出站口"))
        val displayed = requireNotNull(panel)
        controller.presented(displayed)
        assertNull(editor.facts()["pendingEdit"])
        for ((index, text) in listOf("", "你好", "你好麦麦", "小麦小麦", "候选有哪些？", "再说一遍").withIndex()) {
            val id = "filler-$index"
            controller.capture(id, text)
            val intent = if (index == 1) com.autovoice.voicecore.Intent.unknown("unknown") else null
            assertNotNull(controller.adopt(com.autovoice.business.api.AdoptedTurn(id, "", intent)))
            assertSame(displayed, panel)
        }
        for (text in listOf("郑州东站", "刚才说的是哪个")) {
            assertEquals(displayed.prompt, editor.accept(editor.capture(), text, offer("另一家")))
            assertSame(displayed, panel)
        }
        assertTrue(sent.isEmpty())
        controller.capture("select", "")
        controller.transcript("select", "小麦小麦，就选第二个吧")
        controller.adopt(com.autovoice.business.api.AdoptedTurn("select", ""))
        controller.presented(requireNotNull(panel))
        assertTrue(sent.isEmpty())
        controller.capture("confirm", "确认修改")
        controller.adopt(com.autovoice.business.api.AdoptedTurn("confirm", ""))
        assertEquals("郑州东站东出站口", sent.single().waypoints.first().name)
        assertEquals("proof1", evidence.single().place.evidenceRef)
    }

    @Test fun delayedCrossBusinessTurnCannotSuspendANewerList() {
        val controller = NavigationInputController({ panel = it }, { error("unexpected new trip") },
            editing = edit, supportsEdit = { true })
        controller.capture("old", "打开空调")
        edit.accept(edit.capture(), "顺路去万达", offer("万达南店", "万达北店"))
        val current = requireNotNull(panel)
        controller.presented(current)
        val climate = com.autovoice.voicecore.Intent("1.0", "climate", "apply", emptyMap(), 1.0, "local")
        assertNull(controller.adopt(com.autovoice.business.api.AdoptedTurn("old", "", climate)))
        assertSame(current, panel)
        controller.capture("new", "打开空调")
        assertNull(controller.adopt(com.autovoice.business.api.AdoptedTurn("new", "", climate)))
        assertNull(panel)
        assertTrue(say("第二个")!!.contains("继续修改"))
        assertTrue(previews.isEmpty())
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = ["帮我加个万达", "新增一站万达广场", "插入万达广场"])
    fun cloudSelectionAndClickUseSameRouteAndEvidence(utterance: String) {
        val controller = NavigationInputController({ panel = it }, { error("unexpected new trip") },
            activeTrip = { active }, editing = edit, supportsEdit = { true })
        val payload = com.google.gson.JsonParser.parseString("""{
          "segmentId":"seg","kind":"navigation","navigationProposal":{
          "turnId":"add","base":null,"purpose":"SEARCH","queryRef":"q","kind":"RESOLVED",
          "preferences":[],"requirements":[],
          "stops":[{"stopId":"shop","candidates":[
            {"id":"p1","name":"万达南店","point":{"crs":"GCJ02","lat":32,"lon":110},"evidenceRef":"e1"},
            {"id":"p2","name":"万达北店","point":{"crs":"GCJ02","lat":33,"lon":110},"evidenceRef":"e2"}
          ]}]}}""").asJsonObject
        controller.capture("add")
        controller.transcript("add", utterance)
        controller.adopt(com.autovoice.business.api.AdoptedTurn("add", "",
            proposal = com.autovoice.voicecore.GatewayMessage("reply",payload)))
        val choice = requireNotNull(panel)
        controller.presented(choice)
        controller.capture("choice","第二个")
        controller.adopt(com.autovoice.business.api.AdoptedTurn("choice",""))
        controller.click(choice, "p1")
        previews.single()("预览")
        val confirm = requireNotNull(panel)
        controller.presented(confirm)
        controller.capture("confirm","确认")
        controller.click(confirm, confirm.confirm)
        controller.adopt(com.autovoice.business.api.AdoptedTurn("confirm","确认"))
        assertEquals("万达北店", sent.single().waypoints.first().name)
        assertEquals("e2", evidence.single().place.evidenceRef)
    }
}
