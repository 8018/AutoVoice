package com.autovoice.app.navigation

import com.autovoice.business.api.AdoptedTurn
import com.autovoice.navigation.*
import com.autovoice.voicebusiness.navigation.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class NavigationDraftSwitchTest {
    private var active = "trip:1:path"
    private var time = 0L
    private var panel: NavigationPanel? = null
    private val original = NavigationTrip(NavigationTarget("家", 30.0, 110.0),
        listOf(NavigationTarget("学校", 31.0, 111.0), NavigationTarget("超市", 32.0, 112.0)))
    private val edit = InTripEditing({ active }, { original }, { panel = it },
        { _, _, done -> done("路线已更新") }, { _, _, _, _, _ -> error("意外改线") }, now = { time })
    private val input = NavigationInputController({ panel = it }, { error("意外启动导航") },
        savedPlace = { Place("company", "公司", Point(33.0, 113.0, Crs.GCJ02), savedVersion = "1") },
        activeTrip = { active }, editing = edit, supportsEdit = { true }, now = { time })

    private fun say(id: String, text: String): String? {
        input.capture(id, text)
        return input.adopt(AdoptedTurn(id, text))
    }

    private fun ask(): NavigationPanel {
        say("delete", "删除学校")
        input.presented(panel!!)
        say("switch", "去公司")
        assertNull(input.current)
        return requireNotNull(panel).also { assertTrue(it.prompt.contains("放弃")) }
    }

    @Test fun rejectingSwitchRestoresDraftAndRevokesOldQuestion() {
        val switch = ask()
        input.presented(switch)
        say("reject", "继续修改")
        assertTrue(panel!!.prompt.contains("超市"))
        assertFalse(panel!!.prompt.contains("学校"))
        input.click(switch, switch.confirm)
        assertNull(input.current)
    }

    @Test fun onlyPresentedSwitchCanDiscardDraftAndStillRequiresRouteConfirmation() {
        val switch = ask()
        say("early", "确认")
        assertNull(input.current)
        input.presented(switch)
        input.capture("race", "确认")
        input.click(switch, switch.confirm)
        val task = requireNotNull(input.current)
        assertEquals(Step.CONFIRM_TRIP, task.context.step)
        assertEquals(active, task.context.replacing)
        input.adopt(AdoptedTurn("race", "确认"))
        assertSame(task, input.current)
    }

    @Test fun freshCloudDestinationRequiresIndependentDiscardAndSelection() {
        say("delete", "删除学校")
        input.presented(panel!!)
        val payload = com.google.gson.JsonParser.parseString("""{
          "segmentId":"seg","kind":"navigation","navigationProposal":{
          "turnId":"new","base":null,"purpose":"NAVIGATE","queryRef":"q","kind":"RESOLVED",
          "preferences":[],"requirements":[],"stops":[{"stopId":"station","candidates":[
          {"id":"a","name":"南站","point":{"crs":"GCJ02","lat":33,"lon":112},"evidenceRef":"proof"}
          ]}]}}""").asJsonObject
        input.capture("new", "导航去南站")
        input.adopt(AdoptedTurn("new", "", proposal = com.autovoice.voicecore.GatewayMessage("reply", payload)))
        assertNull(input.current)
        val question = requireNotNull(panel)
        input.presented(question)
        assertEquals("DISCARD_DRAFT", input.summary()?.facts?.get("expectation"))
        say("discard", "确认放弃")
        assertEquals(Step.CHOOSE_STOP, input.current?.context?.step)
        assertEquals(active, input.current?.context?.replacing)
        assertEquals("南站", panel!!.options.single().second)
    }

    @Test fun expiredQuestionCannotDiscardDraft() {
        val switch = ask()
        input.presented(switch)
        time += 30_001
        say("late", "确认")
        assertNull(input.current)
        say("resume", "继续修改")
        assertTrue(panel!!.prompt.contains("超市"))
    }

    @Test fun changedPhysicalTripInvalidatesSwitch() {
        val switch = ask()
        input.presented(switch)
        active = "trip:2:new"
        input.click(switch, switch.confirm)
        assertNull(input.current)
    }
}
