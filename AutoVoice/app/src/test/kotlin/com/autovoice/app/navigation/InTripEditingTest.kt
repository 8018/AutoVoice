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

    @Test fun delayedConfirmationRechecksRemainingStopsEvenOnTheSamePath() {
        lateinit var ticket: InTripEditing.Ticket
        val editor = InTripEditing({ active }, { current }, { panel = it },
            { _, _, done -> done("路线") },
            { _, _, _, _, pending -> ticket = pending }, now = { time })
        editor.accept(editor.capture(), "删除第二个", null)
        val shown = panel!!
        editor.presented(shown)
        editor.click(shown, shown.confirm)
        current = base.copy(waypoints = base.waypoints.drop(1))
        assertTrue(ticket.finish(true) { error("驶过站点不可提交") }!!.contains("重新规划"))
        assertNull(ticket.finish(false) { error("不可重复认领") })
        assertNull(panel)
        assertNull(editor.accept(editor.capture(), "重新预览", null))
    }

    @Test fun unverifiedProgressCannotHidePassedStopsDuringLookup() {
        var route = MapActiveTrip(MapTripIdentity("trip", 1, "path"), base)
        var verified = true
        lateinit var ticket: InTripEditing.Ticket
        val editor = InTripEditing({ "trip:1:path" }, { route.trip.takeIf { verified } }, { panel = it },
            { _, _, done -> done("路线") }, { _, _, _, _, pending -> ticket = pending }, activeRoute = { route })
        editor.accept(editor.capture(), "删除超市", null)
        val shown = requireNotNull(panel)
        editor.presented(shown)
        editor.click(shown, requireNotNull(shown.confirm))
        verified = false
        route = route.copy(trip = base.copy(waypoints = base.waypoints.drop(1)),
            passedWaypoints = route.remainingWaypoints.take(1), remainingWaypoints = route.remainingWaypoints.drop(1))
        assertTrue(ticket.finish(false) { error("地点核验失败不可提交") }!!.contains("重新规划"))
        assertNull(panel)
        verified = true
        assertNull(editor.accept(editor.capture(), "重新预览", null))
    }

    @Test fun samePathProgressBeforeConfirmationCannotSubmitTheDisplayedDraft() {
        say("删除第二个")
        previews.single()("路线")
        val shown = panel!!
        edit.presented(shown)
        current = base.copy(waypoints = base.waypoints.drop(1))
        assertEquals("行程已变化，请重新确认", edit.click(shown, shown.confirm))
        assertTrue(sent.isEmpty())
    }

    private fun say(text: String) = edit.accept(edit.capture(), text, null)

    private fun externalEditor() = InTripEditing({ active }, { current }, { panel = it },
        { _, _, done -> done("外部高德路线") },
        { _, trip, refs, _, ticket -> ticket.finish(true) { evidence = refs; sent.add(trip); "已提交" } },
        now = { time }, searchAlong = { _, _, _ -> error("外部地图不能调用应用内的沿途查找") },
        external = { true })

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = [
        "爱情广场后添加途经点东湖。", "在爱情广场之后插入东湖", "在郑州东站前添加途径点东湖"
    ])
    fun insertBetweenExternalWaypoints(text: String) {
        current = base.copy(waypoints = base.waypoints.take(2).mapIndexed { i, p ->
            p.copy(name = listOf("保定爱情广场", "郑州东站")[i])
        })
        val editor = externalEditor()
        editor.accept(editor.capture(), text, offer("东湖公园", "东湖"))
        editor.presented(panel!!)
        editor.accept(editor.capture(), "第一个", null)
        assertTrue(sent.isEmpty())
        editor.presented(panel!!)
        editor.accept(editor.capture(), "确认", null)
        assertEquals(listOf("保定爱情广场", "东湖公园", "郑州东站"), sent.single().waypoints.map { it.name })
        assertEquals(base.destination, sent.single().destination)
    }

    @Test fun cityClarificationRetainsInsertionAnchor() {
        val editor = externalEditor()
        editor.accept(editor.capture(), "学校后添加途经点东湖", null)
        assertTrue(panel!!.prompt.contains("城市"))
        editor.presented(panel!!)
        editor.accept(editor.capture(), "保定东湖公园", offer("东湖公园"))
        editor.presented(panel!!)
        editor.accept(editor.capture(), "确认", null)
        assertEquals(listOf("学校", "东湖公园", "超市", "加油站"), sent.single().waypoints.map { it.name })
    }

    @Test fun deleteNumberAfterWaypointLabel() {
        val editor = externalEditor()
        editor.accept(editor.capture(), "删除途经点一。", null)
        editor.presented(panel!!)
        editor.accept(editor.capture(), "确认", null)
        assertEquals(listOf("超市", "加油站"), sent.single().waypoints.map { it.name })
    }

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

    @Test fun beforeShortNameKeepsTheAnchorAcrossCandidateSelection() {
        current = base.copy(waypoints = base.waypoints.take(2).mapIndexed { i, p ->
            if (i == 1) p.copy(name = "东湖公园") else p
        })
        val editor = externalEditor()
        assertNull(editor.accept(editor.capture(), "午饭前先去广场", null))
        editor.accept(editor.capture(), "东湖前先去爱情广场", offer("广场北门", "广场南门"))
        editor.presented(panel!!)
        editor.accept(editor.capture(), "第二个", null)
        assertTrue(sent.isEmpty())
        editor.presented(panel!!)
        editor.accept(editor.capture(), "确认修改", null)
        assertEquals(listOf("学校", "广场南门", "东湖公园"), sent.single().waypoints.map { it.name })
        assertEquals(base.destination, sent.single().destination)
    }

    @Test fun beforeAmbiguousAnchorAsksWhichExistingStopFirst() {
        current = base.copy(waypoints = base.waypoints.take(2).mapIndexed { i, p -> p.copy(name = "公园$i") })
        val editor = externalEditor()
        editor.accept(editor.capture(), "在公园之前，先去万达", offer("万达"))
        assertTrue(panel!!.prompt.contains("前面"))
        editor.presented(panel!!)
        editor.accept(editor.capture(), "第二个", null)
        editor.presented(panel!!)
        editor.accept(editor.capture(), "确认修改", null)
        assertEquals(listOf("公园0", "万达", "公园1"), sent.single().waypoints.map { it.name })
    }

    @Test fun externalFuelAdditionUsesCloudProofAndRequiresOneVisibleFullRouteConfirmation() {
        val editor = externalEditor()
        editor.accept(editor.capture(), "加一个加油站", offer("北加油站", "南加油站"))
        val choices = requireNotNull(panel)
        assertEquals(listOf("北加油站", "南加油站"), choices.options.map { it.second })
        assertTrue(choices.prompt.contains("未核实是否沿途"))
        editor.presented(choices)
        editor.accept(editor.capture(), "第二个", null)
        val preview = requireNotNull(panel)
        assertTrue(preview.prompt.contains("南加油站，再到学校，再到超市，再到加油站"))
        assertTrue(preview.prompt.contains("终点是家"))
        assertTrue(preview.prompt.contains("已过的站点请先删除"))
        editor.accept(editor.capture(), "确认", null)
        assertTrue(sent.isEmpty())
        editor.presented(preview)
        val old = editor.capture()
        editor.click(preview, preview.confirm)
        editor.accept(old, "确认", null)
        assertEquals("proof1", evidence.single().place.evidenceRef)
        assertEquals("南加油站", sent.single().waypoints.first().name)
        assertEquals(base.waypoints, sent.single().waypoints.drop(1))
        assertEquals(base.destination, sent.single().destination)
    }

    @Test fun externalUnspecifiedAdditionRejectsGuessedPlacesAndSupportsAFirstWaypoint() {
        current = base.copy(waypoints = emptyList())
        val editor = externalEditor()
        editor.accept(editor.capture(), "添加途经点", offer("猜测的地点"))
        assertEquals(Step.NEED_STOP, panel!!.step)
        editor.presented(panel!!)
        editor.accept(editor.capture(), "万达", offer("万达"))
        editor.presented(panel!!)
        editor.accept(editor.capture(), "确认重新发起", null)
        assertEquals("万达", sent.single().waypoints.single().name)
        assertEquals(base.destination, sent.single().destination)
    }

    @Test fun externalMarkedStopIsAnEditableChangeAndOnlyTheLatestOrderIsResubmitted() {
        val editor = externalEditor()
        fun input(text: String, trip: Trip? = null) = editor.accept(editor.capture(), text, trip)
        assertTrue(input("现在还有哪几站")!!.contains("无法读取高德实时进度"))
        input("已过第一站")
        input("不对，是第二个")
        input("撤销")
        assertNull(panel)
        input("跳过第一站")
        input("超市换成万达", offer("万达"))
        input("万达放到第二站")
        editor.presented(panel!!)
        input("确认修改")
        assertEquals(listOf("加油站","万达"), sent.single().waypoints.map { it.name })
        assertEquals(base.destination, sent.single().destination)
    }

    @Test fun externalClearCanBeCancelledAndStaleConfirmationCannotReplaceAnotherHandoff() {
        val editor = externalEditor()
        editor.accept(editor.capture(), "清空途经点", null)
        assertTrue(panel!!.prompt.contains("终点是家"))
        assertTrue(panel!!.prompt.contains("不经过其他站点"))
        editor.presented(panel!!)
        assertTrue(editor.click(panel!!, null)!!.contains("未重新发起"))
        editor.accept(editor.capture(), "删除第一个途经点", null)
        editor.presented(panel!!)
        val authorized = editor.capture()
        active = "other"
        editor.accept(authorized, "确认", null)
        assertTrue(sent.isEmpty())
    }

    @Test fun approvedSixEditConversationOnlyCommitsTheFinalPreviewOnce() {
        say("删除第二个")
        say("不对，是第一个")
        edit.accept(edit.capture(), "再加个万达", offer("万达"))
        say("万达放到超市后面")
        say("加油站也不要了")
        say("算了，恢复加油站")
        assertEquals(6, previews.size)
        previews.dropLast(1).asReversed().forEach { it("旧路线") }
        assertNull(panel!!.confirm)
        assertTrue(sent.isEmpty())
        previews.last()("最新路线")
        edit.presented(panel!!)
        val race = edit.capture()
        say("确认")
        edit.accept(race, "确认", null)
        assertEquals(listOf("超市", "万达", "加油站"), sent.single().waypoints.map { it.name })
        assertEquals(base.destination, sent.single().destination)
        assertEquals("proof0", evidence.single().place.evidenceRef)
    }

    @Test fun compoundAddsNextDespiteNonLeadingFocusAndOnlyCommitsTheChosenPlace() {
        val mall = Place("mall", "万达广场", Point(35.1, 111.1, Crs.GCJ02), evidenceRef = "mall-proof")
        edit.accept(edit.capture(), "在超市后面加万达", Trip(Purpose.SEARCH,
            listOf(Stop("m", "万达", listOf(mall))), queryRef = "mall-query"))
        edit.accept(edit.capture(), "刚才那个不要了，再帮我找个加油站", offer("北加油站", "南加油站"))
        previews.single()("旧预览")
        assertNull(panel!!.confirm)
        assertEquals("万达广场", edit.facts()["focusedStop"])
        edit.presented(panel!!)
        say("第二个")
        assertEquals(2, previews.size)
        assertTrue(sent.isEmpty())
        previews.last()("路线")
        edit.presented(panel!!)
        say("就这样")
        assertEquals(listOf("南加油站", "学校", "超市", "加油站"), sent.single().waypoints.map { it.name })
        assertEquals("proof1", evidence.single().place.evidenceRef)
    }

    @Test fun failedCompoundLeavesDraftAndUndoRevertsBothOperationsTogether() {
        say("学校放到第二站")
        previews.single()("旧路线")
        edit.presented(panel!!)
        val old = edit.capture()
        say("刚才那个不要了，再帮我找个加油站")
        edit.accept(old, "确认", null)
        assertEquals("学校", edit.facts()["focusedStop"])
        assertEquals("ADD", edit.facts()["pendingEdit"])
        assertEquals(1, previews.size)
        assertTrue(sent.isEmpty())
        edit.presented(panel!!)
        edit.accept(edit.capture(), "北加油站", offer("北加油站"))
        assertTrue(panel!!.prompt.contains("北加油站，再到超市，再到加油站"))
        say("撤销刚才的操作")
        previews.last()("路线")
        edit.presented(panel!!)
        say("确认")
        assertEquals(listOf("超市", "学校", "加油站"), sent.single().waypoints.map { it.name })
        assertTrue(evidence.isEmpty())
    }

    @Test fun ambiguousCompoundRetainsNextPositionAfterRouteClarification() {
        twoMalls()
        edit.accept(edit.capture(), "万达不去了，再加个加油站", offer("北加油站"))
        assertTrue(previews.isEmpty())
        edit.presented(panel!!)
        say("第二个途经点")
        previews.single()("路线")
        edit.presented(panel!!)
        say("确认")
        assertEquals(listOf("北加油站","学校","万达西店"), sent.single().waypoints.map { it.name })
    }

    @Test fun explicitFuelReplacementIgnoresOtherFocusAndExcludesCurrentPlace() {
        say("学校放到第二站")
        val old = Place("old", "加油站", Point(33.0, 111.0, Crs.GCJ02), evidenceRef = "old")
        val fresh = Place("new", "新加油站", Point(33.2, 111.0, Crs.GCJ02), evidenceRef = "new")
        edit.accept(edit.capture(), "换一家加油站", Trip(Purpose.SEARCH,
            listOf(Stop("s", "加油站", listOf(old, fresh))), queryRef = "q"))
        assertEquals(2, previews.size)
        previews.last()("新路线")
        edit.presented(panel!!)
        say("确认")
        assertEquals(listOf("超市", "学校", "新加油站"), sent.single().waypoints.map { it.name })
        assertEquals("new", evidence.single().place.evidenceRef)
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = ["顺路去加油站", "加一个加油站", "新增一站加油站", "添加途经点加油站"])
    fun genericFuelAddUsesActivePathInsteadOfAnUnscopedCloudResult(text: String) {
        val calls = mutableListOf<MapAlongCategory>()
        val editor = InTripEditing({ "trip:1:path" }, { base }, { panel = it },
            { _, _, _ -> error("未收到沿途结果") }, { _, _, _, _, _ -> error("未确认") },
            searchAlong = { category, valid, done ->
                assertTrue(valid())
                calls.add(category)
                done(null)
            })
        editor.accept(editor.capture(), text, offer("非沿途推荐"))
        assertEquals(listOf(MapAlongCategory.GAS), calls)
        assertTrue(panel!!.prompt.contains("原草稿未变"))
    }

    @Test fun alongSearchOwnsCompoundSelectionAndDoesNotReplayOnProgress() {
        val id = MapTripIdentity("trip", 1, "path")
        val route = MapActiveTrip(id, base)
        var search: MapSearch? = null
        val calls = mutableListOf<MapAlongCategory>()
        val editor = InTripEditing({ "trip:1:path" }, { base }, { panel = it },
            { _, _, done -> previews.add(done) },
            { _, trip, _, _, ticket -> ticket.finish(true) { sent.add(trip); "已提交" } },
            along = { search }, activeRoute = { route }, searchAlong = { category, valid, done ->
                assertTrue(valid())
                calls.add(category)
                search = MapSearch("search", id)
                done(search)
            })
        editor.accept(editor.capture(), "学校放到第二站", null)
        editor.accept(editor.capture(), "刚才那个不要了，再帮我找个加油站", offer("非沿途地点"))
        assertEquals(listOf(MapAlongCategory.GAS), calls)
        assertEquals("1", editor.facts()["draftRevision"])
        val results = listOf("甲加油站", "乙加油站").mapIndexed { index, name ->
            MapAlongStop(NavigationTarget(name, 34.0 + index, 111.0))
        }
        search = MapSearch("search", id, results)
        val snapshot = NavigationRouteSnapshot(active = route, search = search)
        editor.routeUpdated(snapshot)
        val list = requireNotNull(panel)
        editor.routeUpdated(snapshot)
        assertSame(list, panel)
        assertEquals(listOf("甲加油站", "乙加油站"), list.options.map { it.second })
        editor.presented(list)
        editor.fromMap(snapshot, 1)
        editor.routeUpdated(snapshot)
        assertEquals(2, previews.size)
        assertEquals("2", editor.facts()["draftRevision"])
        assertNull(editor.click(list, list.options.first().first))
        previews.last()("路线")
        editor.presented(panel!!)
        editor.accept(editor.capture(), "确认", null)
        assertEquals(listOf("乙加油站", "超市", "加油站"), sent.single().waypoints.map { it.name })
    }

    @Test fun lateSearchStartAndDuplicateCallbackCannotConsumeAnotherEdit() {
        val id = MapTripIdentity("trip", 1, "path")
        var search: MapSearch? = null
        lateinit var valid: () -> Boolean
        lateinit var complete: (MapSearch?) -> Unit
        val editor = InTripEditing({ "trip:1:path" }, { base }, { panel = it },
            { _, _, done -> previews.add(done) }, { _, _, _, _, _ -> error("no authorization") },
            along = { search }, searchAlong = { _, check, done -> valid = check; complete = done })
        editor.accept(editor.capture(), "换个加油站", null)
        assertTrue(valid())
        val first = complete
        editor.accept(editor.capture(), "学校放到第二站", null)
        assertFalse(valid())
        editor.accept(editor.capture(), "超市不去了，再加个加油站", null)
        search = MapSearch("s", id, listOf(MapAlongStop(NavigationTarget("东站", 34.0, 111.0))))
        first(search)
        assertEquals(1, previews.size)
        assertTrue(valid())
        complete(search)
        assertFalse(valid())
        complete(search)
        assertEquals(2, previews.size)
        assertTrue(panel!!.prompt.contains("东站，再到学校，再到加油站"))
    }

    @Test fun refreshedMapSearchCannotApplyAnOldOrdinalToAnotherList() {
        val id = MapTripIdentity("trip", 1, "path")
        val route = MapActiveTrip(id, base)
        var search: MapSearch? = null
        val values = listOf("东站", "西站").mapIndexed { index, name ->
            MapAlongStop(NavigationTarget(name, 34.0 + index, 111.0))
        }
        val editor = InTripEditing({ "trip:1:path" }, { base }, { panel = it },
            { _, _, done -> previews.add(done) }, { _, _, _, _, _ -> error("no authorization") },
            along = { search }, searchAlong = { _, _, done ->
                search = MapSearch("first", id, values)
                done(search)
            })
        editor.accept(editor.capture(), "换一家加油站", null)
        val old = requireNotNull(panel)
        editor.presented(old)
        val frozen = editor.capture()
        search = MapSearch("second", id, values.reversed())
        editor.routeUpdated(NavigationRouteSnapshot(active = route, search = search))
        assertNull(editor.click(old, old.options.last().first))
        editor.accept(frozen, "第二个", null)
        assertEquals(Step.NEED_STOP, panel!!.step)
        assertEquals("0", editor.facts()["draftRevision"])
        assertTrue(previews.isEmpty())
    }

    @Test fun searchFailureOrCancellationCannotRemoveTheOriginalStop() {
        val id = MapTripIdentity("trip", 1, "path")
        val route = MapActiveTrip(id, base)
        var search: MapSearch? = null
        val editor = InTripEditing({ "trip:1:path" }, { base }, { panel = it },
            { _, _, done -> previews.add(done) },
            { _, _, _, _, _ -> error("no authorization") },
            along = { search }, searchAlong = { _, _, done -> search = MapSearch("s", id); done(search) })
        editor.accept(editor.capture(), "超市不去了，再加个加油站", null)
        search = null
        editor.routeUpdated(NavigationRouteSnapshot(active = route))
        assertEquals("0", editor.facts()["draftRevision"])
        assertEquals(Step.NEED_STOP, panel!!.step)
        editor.accept(editor.capture(), "取消修改", null)
        search = MapSearch("s", id, listOf(MapAlongStop(NavigationTarget("东站", 34.0, 111.0))))
        editor.routeUpdated(NavigationRouteSnapshot(active = route, search = search))
        assertNull(panel)
        assertTrue(previews.isEmpty())
    }

    @Test fun samePathVerificationLossRevokesBothVoiceAndButtonBeforeRepreview() {
        val route = MapActiveTrip(MapTripIdentity("trip", 1, "path"), base)
        val snapshot = NavigationRouteSnapshot(active = route)
        var verified = true
        var identity: String? = "trip:1:path"
        val editor = InTripEditing({ identity }, { base.takeIf { verified } },
            { panel = it }, { _, _, done -> previews.add(done) },
            { _, _, _, _, _ -> error("不可复用旧确认") }, activeRoute = { route })
        editor.accept(editor.capture(), "删除超市", null)
        previews.single()("旧预览")
        val old = requireNotNull(panel)
        editor.presented(old)
        val voice = editor.capture()
        verified = false
        editor.routeUpdated(snapshot)
        assertNull(panel!!.confirm)
        verified = true
        repeat(2) { editor.routeUpdated(snapshot) }
        assertEquals(2, previews.size)
        previews.last()("新预览")
        editor.presented(panel!!)
        editor.accept(voice, "确认", null)
        editor.click(old, old.confirm)
        assertTrue(panel!!.prompt.contains("新预览"))
        identity = null
        editor.routeUpdated(NavigationRouteSnapshot())
        assertNull(panel)
    }

    @Test fun verifiedPassageDropsOnlyAnUntouchedPrefixAndRequiresFreshConfirmation() {
        val id = MapTripIdentity("trip", 1, "path")
        var route = MapActiveTrip(id, base)
        var verified = true
        val editor = InTripEditing({ "trip:${route.identity.revision}:path" }, { route.trip.takeIf { verified } },
            { panel = it }, { _, _, done -> previews.add(done) },
            { _, trip, _, _, ticket -> ticket.finish(true) { sent.add(trip); "已提交" } }, activeRoute = { route })
        editor.accept(editor.capture(), "删除超市", null)
        previews.single()("旧路线")
        editor.presented(panel!!)
        val old = editor.capture()
        verified = false
        route = route.copy(identity = id.copy(revision = 2), trip = base.copy(waypoints = base.waypoints.drop(1)),
            passedWaypoints = route.remainingWaypoints.take(1), remainingWaypoints = route.remainingWaypoints.drop(1))
        val snapshot = NavigationRouteSnapshot(active = route)
        editor.routeUpdated(snapshot)
        editor.accept(old, "确认", null)
        assertEquals(1, previews.size)
        verified = true
        repeat(3) { editor.routeUpdated(snapshot) }
        assertEquals(2, previews.size)
        assertTrue(sent.isEmpty())
        previews.last()("新路线")
        editor.presented(panel!!)
        editor.accept(editor.capture(), "确认", null)
        assertEquals(listOf("加油站"), sent.single().waypoints.map { it.name })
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

    private fun twoMalls() {
        current = base.copy(waypoints = base.waypoints.mapIndexed { i, target ->
            if (i == 0) target else target.copy(name = if (i == 1) "万达东店" else "万达西店")
        })
    }

    @Test fun replaceClarificationSeparatesRouteAndSearchOrdinals() {
        twoMalls()
        edit.accept(edit.capture(), "把万达换成机场", offer("机场东门", "机场西门"))
        val routeList = requireNotNull(panel)
        say("最后一个")
        assertSame(routeList, panel)
        edit.presented(routeList)
        say("最后一个")
        assertEquals(listOf("机场东门", "机场西门"), panel!!.options.map { it.second })
        assertNull(edit.click(routeList, routeList.options.first().first))
        edit.presented(panel!!)
        say("选最后一个")
        previews.single()("预览")
        edit.presented(panel!!)
        say("确认")
        assertEquals(listOf("学校", "万达东店", "机场西门"), sent.single().waypoints.map { it.name })
        assertEquals("proof1", evidence.single().place.evidenceRef)
    }

    @Test fun moveClarifiesSourceAndAnchorAndAllowsUndo() {
        twoMalls()
        say("把万达移到最前面")
        edit.presented(panel!!)
        say("第二个")
        say("把学校放到万达后面")
        edit.presented(panel!!)
        say("下一首")
        say("最后一个")
        assertEquals(1, previews.size)
        say("继续修改")
        edit.presented(panel!!)
        say("西店")
        assertEquals(2, previews.size)
        assertTrue(panel!!.prompt.contains("万达东店，再到万达西店，再到学校"))
        say("撤销")
        previews.last()("预览")
        edit.presented(panel!!)
        say("确认")
        assertEquals(listOf("万达东店", "学校", "万达西店"), sent.single().waypoints.map { it.name })
    }

    @Test fun cancelAmbiguousInsertionDropsPendingOffer() {
        twoMalls()
        edit.accept(edit.capture(), "在万达后面加机场", offer("机场"))
        assertEquals(3, panel!!.options.size)
        edit.presented(panel!!)
        say("取消修改")
        say("最后一个")
        assertNull(panel)
        assertTrue(previews.isEmpty())
    }

    @Test fun ambiguousDeletionAcceptsOrdinalOnlyAfterShowingRouteOrder() {
        current = base.copy(waypoints = base.waypoints.mapIndexed { index, target ->
            if (index == 0) target else target.copy(name = if (index == 1) "万达东店" else "万达西店")
        })
        say("删除万达")
        assertEquals(listOf("学校", "万达东店", "万达西店"), panel!!.options.map { it.second })
        say("第二个")
        assertTrue(previews.isEmpty())
        edit.presented(panel!!)
        say("第二个")
        previews.single()("新路线")
        assertTrue(sent.isEmpty())
        edit.presented(panel!!)
        say("确认")
        assertEquals(listOf("学校", "万达西店"), sent.single().waypoints.map { it.name })
    }

    @Test fun previousRequiresTheFocusedStopInTheDisplayedRouteOrder() {
        say("删除一个途经点")
        edit.presented(panel!!)
        say("上一个")
        assertTrue(previews.isEmpty())
        say("把学校移到最后")
        say("删除一个途经点")
        say("上一个")
        assertEquals(1, previews.size)
        edit.presented(panel!!)
        say("上一个")
        previews.last()("预览")
        edit.presented(panel!!)
        say("确认")
        assertEquals(listOf("超市", "学校"), sent.single().waypoints.map { it.name })
    }

    @Test fun restoreByNameInvalidatesOldPreviewAndPreservesPreviousDeletion() {
        say("超市不去了")
        say("加油站也删了")
        say("还是把加油站加回来")
        assertEquals(3, previews.size)
        previews[1]("过期")
        assertNull(panel!!.confirm)
        previews.last()("新路线")
        edit.presented(panel!!)
        say("确认")
        assertEquals(listOf("学校", "加油站"), sent.single().waypoints.map { it.name })
    }

    @Test fun clearAllNeedsWaypointContextAndNeverSelectsJustOne() {
        say("删掉一个途经点")
        assertEquals(3, panel!!.options.size)
        say("全部删掉")
        assertTrue(previews.isEmpty())
        say("删除一个途经点")
        edit.presented(panel!!)
        say("全部删掉")
        previews.single()("新路线")
        edit.presented(panel!!)
        say("确认")
        assertTrue(sent.single().waypoints.isEmpty())
    }

    @Test fun restoringByNameCannotDuplicateAnAddedLocation() {
        say("删除超市")
        val place = Place("s", "商场", Point(32.0, 111.0, Crs.GCJ02), evidenceRef = "proof")
        edit.accept(edit.capture(), "添加商场", Trip(Purpose.SEARCH,
            listOf(Stop("s", "商场", listOf(place))), queryRef = "q"))
        say("恢复超市")
        assertEquals(2, previews.size)
        assertNull(panel!!.confirm)
    }
    private fun offer(vararg names: String) = Trip(Purpose.SEARCH,
        listOf(Stop("s", "万达", names.mapIndexed { index, name ->
            Place("p$index", name, Point(32.1 + index, 111.1, Crs.GCJ02), evidenceRef = "proof$index")
        })), queryRef = "q")

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = ["把超市改成万达", "超市改为万达", "把超市换成万达"])
    fun replaceOnlyTheNamedWaypoint(utterance: String) {
        edit.accept(edit.capture(), utterance, offer("万达"))
        previews.single()("路线")
        edit.presented(panel!!)
        say("确认")
        assertEquals(listOf("学校", "万达", "加油站"), sent.single().waypoints.map { it.name })
        assertEquals(base.destination, sent.single().destination)
    }

    @Test fun timeReferenceDoesNotStartWaypointEditing() {
        assertNull(say("午饭后去开会"))
        assertNull(say("午饭之后再去开会"))
        assertNull(panel)
        assertTrue(previews.isEmpty())
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = ["在超市后面加万达", "超市之后再去万达", "在第二站后，再加万达"])
    fun insertionAndReferenceAfterVerifiedReroute(utterance: String) {
        edit.accept(edit.capture(), utterance, offer("万达"))
        previews.single()("路线")
        edit.presented(panel!!)
        say("确认")
        current = sent.single()
        assertEquals(listOf("学校", "超市", "万达", "加油站"), current.waypoints.map { it.name })
        active = "a:2:new"
        say("刚才加的那个不要了")
        previews.last()("新路线")
        edit.presented(panel!!)
        say("确认")
        assertEquals(base, sent.last())
    }

    @Test fun explicitReturnCanSelectPreviouslyShownCandidateButNotConfirm() {
        edit.accept(edit.capture(), "顺路去万达", offer("万达南店", "万达北店"))
        edit.presented(panel!!)
        say("空调22度")
        assertNull(say("好的"))
        assertNull(say("取消"))
        say("刚才那个万达选第二个")
        previews.single()("预览")
        assertTrue(sent.isEmpty())
        edit.presented(panel!!)
        say("确认")
        assertEquals(base.destination, sent.single().destination)
        assertEquals("万达北店", sent.single().waypoints.first().name)
    }

    @Test fun staleOrUnseenReferenceMustShowListAgain() {
        edit.accept(edit.capture(), "顺路去万达", offer("万达南店", "万达北店"))
        edit.pause()
        say("刚才那个万达选第二个")
        assertEquals(2, panel!!.options.size)
        edit.presented(panel!!)
        say("下一首")
        time = 30_001
        say("刚才那个万达选第二个")
        assertEquals(2, panel!!.options.size)
        assertTrue(previews.isEmpty())
    }

    @Test fun affirmationDoesNotSelectStoreWithMatchingPrefix() {
        edit.accept(edit.capture(), "顺路去超市", offer("好又多", "家乐福"))
        edit.presented(panel!!)
        say("好")
        assertTrue(previews.isEmpty())
        assertTrue(sent.isEmpty())
    }

    @Test fun partialNameMustMatchOneShownOption() {
        edit.accept(edit.capture(), "顺路去万达", offer("万达南店", "万达北店"))
        edit.presented(panel!!)
        say("选万达")
        assertTrue(previews.isEmpty())
        edit.presented(panel!!)
        say("选北店")
        previews.single()("预览")
        edit.presented(panel!!)
        say("确认")
        assertEquals("万达北店", sent.single().waypoints.first().name)
    }

    @Test fun resumeDeleteByNameAfterInterrupt() {
        say("删除一个途经点")
        edit.presented(panel!!)
        say("天气怎么样")
        say("继续修改")
        edit.presented(panel!!)
        say("超市")
        previews.single()("预览")
        edit.presented(panel!!)
        say("确认")
        assertEquals(listOf("学校","加油站"), sent.single().waypoints.map { it.name })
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

    @Test fun askingAgainDoesNotRenewTheSelectionDeadline() {
        edit.accept(edit.capture(), "顺路去万达", offer("万达南店", "万达北店"))
        val choices = requireNotNull(panel)
        edit.presented(choices)
        time = 29_999
        assertEquals(choices.prompt, say("选万达"))
        assertEquals(choices.prompt, say("请再说一遍"))
        edit.presented(requireNotNull(panel))
        time = 30_001
        say("第二个")
        assertTrue(previews.isEmpty())
        assertTrue(sent.isEmpty())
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

    @Test fun candidatePauseResumeAndSwitch() {
        edit.accept(edit.capture(), "顺路去万达", offer("万达南店","万达北店"))
        edit.presented(panel!!)
        say("空调22度")
        say("第二个")
        assertTrue(previews.isEmpty())
        say("继续修改")
        edit.presented(panel!!)
        say("第二个")
        previews.single()("预览")
        edit.presented(panel!!)
        say("换一家")
        previews.last()("新预览")
        edit.presented(panel!!)
        say("确认")
        assertEquals("万达南店", sent.single().waypoints.first().name)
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

    @Test fun mapSelectionRejectsStaleSearchAndRequiresConfirmation() {
        val id = MapTripIdentity("trip", 1, "path")
        active = "trip:1:path"
        val search = MapSearch("op", id, listOf(MapAlongStop(NavigationTarget("水站", 31.0, 112.0))))
        val snapshot = NavigationRouteSnapshot(active = MapActiveTrip(id, base), search = search)
        val fromMap = InTripEditing({ active }, { base }, { panel = it }, { _, _, done -> done("预览") },
            { _, trip, _, _, ticket -> ticket.finish(true) { sent.add(trip); "已提交" } }, along = { search })
        fromMap.fromMap(snapshot.copy(search = search.copy(operationId = "old")), 0)
        assertNull(panel)
        fromMap.fromMap(snapshot, 0)
        assertTrue(sent.isEmpty())
        val shown = requireNotNull(panel)
        fromMap.presented(shown)
        fromMap.click(shown, shown.confirm)
        assertEquals("水站", sent.single().waypoints.first().name)
    }

    @Test fun noImplicitSelectionOrLostConstraints() {
        say("删除一个途经点")
        edit.presented(panel!!)
        say("删除不存在的站")
        edit.presented(panel!!)
        say("第二个")
        assertTrue(previews.isEmpty())
        assertTrue(say("顺路去机场，别走高速")!!.contains("无法"))
        say("途经点都删掉")
        previews.single()("十公里")
        edit.presented(panel!!)
        say("确认")
        assertTrue(sent.single().waypoints.isEmpty())
    }

    @Test fun addThenDeleteWithProofAndPause() {
        val point = com.autovoice.navigation.Point(32.1, 111.1, com.autovoice.navigation.Crs.GCJ02)
        val place = com.autovoice.navigation.Place("p", "万达", point, evidenceRef = "proof")
        val offer = com.autovoice.navigation.Trip(com.autovoice.navigation.Purpose.SEARCH,
            listOf(com.autovoice.navigation.Stop("s", "万达", listOf(place))), queryRef = "q")
        edit.accept(edit.capture(), "添加途经点万达", offer)
        previews.single()("路线")
        edit.presented(panel!!)
        say("空调22度")
        say("确认")
        assertTrue(sent.isEmpty())
        say("把超市删掉")
        previews.last()("新路线")
        edit.presented(panel!!)
        say("确认")
        assertEquals(listOf("万达", "学校", "加油站"), sent.single().waypoints.map { it.name })
    }

    @Test fun correctionAndRace() {
        say("删除第二个途经点")
        say("不对，是第一个")
        previews.first()("过期")
        assertNull(panel!!.confirm)
        previews.last()("十公里")
        edit.presented(panel!!)
        val frozen = edit.capture()
        edit.accept(frozen, "确认", null)
        edit.accept(frozen, "确认", null)
        assertEquals(listOf("超市", "加油站"), sent.single().waypoints.map { it.name })
        assertEquals(base.destination, sent.single().destination)
    }

    @Test fun missingPlaceNeedsPresentedQuestion() {
        say("添加途经点")
        edit.accept(edit.capture(), "万达", offer("万达"))
        assertTrue(previews.isEmpty())
        say("添加途经点")
        edit.presented(panel!!)
        assertNull(edit.accept(edit.capture(), "导航去万达", offer("万达")))
        assertTrue(previews.isEmpty())
    }

    @Test fun listAndClearOnlyAfterRenderingTheCurrentRoute() {
        say("现在还有哪几站")
        val listed = requireNotNull(panel)
        assertTrue(listed.prompt.contains("第1个学校，第2个超市，第3个加油站，终点是家"))
        edit.presented(listed)
        say("都删了")
        previews.single()("直达")
        assertTrue(sent.isEmpty())
        edit.presented(panel!!)
        say("确认")
        assertEquals(base.copy(waypoints = emptyList()), sent.single())
    }

    @Test fun domainKeywordsInsideAPlaceDoNotSuppressAnExplicitRouteEdit() {
        current = base.copy(waypoints = listOf(base.waypoints.first().copy(name = "音乐广场")))
        assertFalse(InTripEditing.isEditRequest("请帮我把空调改成22度"))
        assertFalse(InTripEditing.isEditRequest("删除闹钟"))
        assertTrue(InTripEditing.isEditRequest("删除音乐广场"))
        assertTrue(InTripEditing.isEditRequest("删除音乐途经点"))
        say("删除音乐广场")
        previews.single()("路线")
        edit.presented(panel!!)
        say("确认")
        assertTrue(sent.single().waypoints.isEmpty())
    }

    @Test fun nonNavigationEditsSuspendTheQuestionWithoutDiscardingTheDraft() {
        say("删除学校")
        for (text in listOf("把空调改成22度", "删除闹钟", "删除明早七点的闹钟", "主驾空调改为23度")) {
            say("删除一个途经点")
            edit.presented(panel!!)
            assertNull(say(text))
            assertNull(panel)
            assertNull(say("确认"))
            say("继续修改")
            assertEquals(listOf("超市", "加油站"), panel!!.options.map { it.second })
        }
        edit.presented(panel!!)
        say("第二个")
        previews.last()("路线")
        edit.presented(panel!!)
        say("就这样")
        assertEquals(listOf("超市"), sent.single().waypoints.map { it.name })
    }

    @Test fun ambiguousInsertionButtonsRejectExpiredAndUnknownOptions() {
        twoMalls()
        edit.accept(edit.capture(), "万达后面再加机场", offer("机场"))
        val question = requireNotNull(panel)
        edit.presented(question)
        assertTrue(edit.click(question, "missing")!!.contains("失效"))
        assertSame(question, panel)
        time += 30_001
        assertTrue(edit.click(question, question.options[1].first)!!.contains("过期"))
        say("继续修改")
        val fresh = requireNotNull(panel)
        edit.presented(fresh)
        edit.click(fresh, fresh.options[1].first)
        previews.single()("预览")
        edit.presented(panel!!)
        say("确认")
        assertEquals(listOf("学校", "万达东店", "机场", "万达西店"), sent.single().waypoints.map { it.name })
    }

    @Test fun undoToOriginalRetiresPreviewAndRemovesQuestions() {
        say("删除第二个")
        assertTrue(say("撤销刚才的操作")!!.contains("原路线"))
        previews.single()("迟到")
        assertNull(panel)
        assertNull(say("就这样"))
        assertTrue(sent.isEmpty())
    }

    @Test fun overflowDoesNotChangeEarlierEditsOrEvidence() {
        edit.accept(edit.capture(), "添加万达", offer("万达"))
        val extra = Place("extra", "机场", Point(35.8, 110.1, Crs.GCJ02), evidenceRef = "extra")
        val offer = Trip(Purpose.SEARCH, listOf(Stop("extra", "机场", listOf(extra))), queryRef = "other")
        assertTrue(edit.accept(edit.capture(), "添加机场", offer)!!.contains("四个"))
        previews.single()("旧路线")
        assertNull(panel!!.confirm)
        say("重新预览")
        previews.last()("新路线")
        edit.presented(panel!!)
        say("确认")
        assertEquals("万达", sent.single().waypoints.first().name)
        assertEquals("proof0", evidence.single().place.evidenceRef)
    }

    @Test fun expiredInputsCannotSubmitOrSwitchTheDraft() {
        var submits = 0
        fun start(input: InTripEditing.Input) = edit.startProposal(input, "机场") { submits++; "已接收" }
        assertEquals("已接收", start(edit.capture()))
        say("删除第二个")
        val frozen = edit.capture()
        time += 300_001
        assertTrue(start(frozen).contains("过期"))
        say("删除学校")
        val stale = edit.capture()
        time += 300_001
        assertTrue(edit.accept(stale, "确认", null)!!.contains("过期"))
        say("删除学校")
        start(edit.capture())
        edit.presented(panel!!)
        assertNull(say("天气怎么样"))
        assertNull(say("好的"))
        assertEquals(1, submits)
        assertTrue(sent.isEmpty())
    }

    @Test fun mapAndVoiceAddRequireMatchingSearchAndCannotBypassPendingDeletion() {
        val id = MapTripIdentity("trip", 1, "path")
        val search = MapSearch("op", id, listOf(MapAlongStop(base.destination),
            MapAlongStop(NavigationTarget("水站", 31.0, 112.0))))
        var latest: MapSearch? = null
        val snapshot = NavigationRouteSnapshot(active = MapActiveTrip(id, base), search = search)
        val editor = InTripEditing({ "trip:1:path" }, { base }, { panel = it },
            { _, _, done -> previews.add(done) },
            { _, trip, _, _, ticket -> ticket.finish(true) { sent.add(trip); "已提交" } }, along = { latest })
        fun add(text: String) = editor.accept(editor.capture(), text, null)
        assertTrue(add("第一个加进去")!!.contains("先搜索"))
        latest = search.copy(identity = id.copy(revision = 2))
        assertTrue(add("第一个加进去")!!.contains("过期"))
        latest = search
        assertTrue(add("第三个加进去")!!.contains("没有"))
        assertTrue(add("第一个加进去")!!.contains("已在行程中"))
        assertNull(editor.facts()["draftRevision"])
        add("删除一个途经点")
        editor.presented(panel!!)
        assertTrue(editor.fromMap(snapshot, 1)!!.contains("当前修改候选"))
        assertTrue(add("第二个加进去")!!.contains("当前修改候选"))
        assertTrue(previews.isEmpty())
        add("取消修改")
        add("第二个加进去")
        previews.single()("路线")
        editor.presented(panel!!)
        add("确认")
        assertEquals("水站", sent.single().waypoints.first().name)
    }

    @Test fun pausedSearchAndExpiredMapClickCannotReplaceTheFocusedStop() {
        val id = MapTripIdentity("trip", 1, "path")
        var latest: MapSearch? = null
        val calls = mutableListOf<MapAlongCategory>()
        val editor = InTripEditing({ "trip:1:path" }, { base }, { panel = it },
            { _, _, done -> previews.add(done) }, { _, _, _, _, _ -> error("未确认") },
            now = { time }, along = { latest }, searchAlong = { category, _, done ->
                calls.add(category)
                latest = MapSearch("op${calls.size}", id)
                done(latest)
            })
        fun accept(text: String) = editor.accept(editor.capture(), text, null)
        accept("加油站放到第一站")
        accept("换一家")
        editor.pause()
        assertEquals("REPLACE", editor.facts()["pendingEdit"])
        accept("继续修改")
        assertEquals(Step.NEED_STOP, panel!!.step)
        accept("换一家")
        assertEquals(listOf(MapAlongCategory.GAS, MapAlongCategory.GAS), calls)
        latest = latest!!.copy(results = listOf("东站","西站").mapIndexed { i, name ->
            MapAlongStop(NavigationTarget(name, 35.0 + i, 111.0))
        })
        val snapshot = NavigationRouteSnapshot(active = MapActiveTrip(id, base), search = latest)
        editor.routeUpdated(snapshot)
        editor.presented(panel!!)
        time += 30_001
        assertTrue(editor.fromMap(snapshot, 0)!!.contains("最新候选"))
        assertEquals(1, previews.size)
        assertEquals("加油站", editor.facts()["focusedStop"])
    }

    @Test fun departureAndCancellation() {
        say("删除一个途经点")
        edit.presented(panel!!)
        say("第二个")
        previews.single()("预览")
        edit.presented(panel!!)
        val frozen = edit.capture()
        active = "b"
        edit.accept(frozen, "确认", null)
        assertTrue(sent.isEmpty())
        say("把超市删掉")
        say("取消修改")
        previews.last()("迟到")
        assertNull(panel)
    }
}
