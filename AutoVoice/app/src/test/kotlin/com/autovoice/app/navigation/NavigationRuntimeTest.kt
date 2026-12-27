package com.autovoice.app.navigation

import android.content.Context
import android.view.View
import com.autovoice.navigation.Crs
import com.autovoice.navigation.Place
import com.autovoice.navigation.Point
import com.autovoice.navigation.Purpose
import com.autovoice.navigation.Stop
import com.autovoice.navigation.Trip
import com.autovoice.business.navigation.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class NavigationRuntimeTest {
    private class Dispatcher : NavigationDispatcher {
        var now = 0L
        val timers = mutableMapOf<Runnable, Long>()
        override fun elapsedMs() = now
        var isMain = true
        val posted = mutableListOf<Runnable>()
        override fun isMainThread() = isMain
        override fun post(task: Runnable) { posted.add(task) }
        fun drain() {
            isMain = true
            while (posted.isNotEmpty()) posted.removeAt(0).run()
        }
        override fun postDelayed(task: Runnable, delayMs: Long) { timers[task] = now + delayMs }
        override fun removeCallbacks(task: Runnable) { timers.remove(task) }
        override fun clear() = timers.clear()
        fun advance(ms: Long) {
            now += ms
            timers.filterValues { it <= now }.keys.forEach { timers.remove(it); it.run() }
        }
    }

    private open class MapAdapter(val emit: (NavigationMapEvent) -> Unit) : AndroidNavigationMap {
        lateinit var plan: MapPlanRequest
        lateinit var start: MapStart
        var stopped: MapTripIdentity? = null
        var closed = false
        var starts = 0
        val stops = mutableListOf<MapTripIdentity>()
        var observed: MapObservation = MapObservation.Unknown
        override fun reconcile(start: MapStart) = observed
        override fun plan(request: MapPlanRequest): Boolean { plan = request; return true }
        override fun start(request: MapStart, authorize: MapAuthorization): Boolean { if (!authorize()) return false; starts++; start = request; return true }
        override fun stop(operationId: String, identity: MapTripIdentity): Boolean {
            stops += identity
            stopped = identity
            return true
        }
        override fun search(operationId: String, identity: MapTripIdentity, category: MapAlongCategory) = true
        override fun setGuidanceMuted(muted: Boolean) = true
        override fun setGuidanceVolume(volume: Float) = true
        override fun applyView(action: MapViewAction) = true
        override fun createView(context: Context): View? = null
        override fun resumeView(view: View) = Unit
        override fun pauseView(view: View) = Unit
        override fun releaseView(view: View) = Unit
        override fun detachForRecovery() = Unit
        override fun close() { closed = true }
        fun routes() = emit(NavigationMapEvent.Routes(plan.id, listOf(MapRoute("path", 1200, 130, null))))
    }

    /** A second provider confirms inline, before returning from the physical start call. */
    private class InlineMap(emit: (NavigationMapEvent) -> Unit) : MapAdapter(emit) {
        override fun start(request: MapStart, authorize: MapAuthorization): Boolean {
            if (!super.start(request, authorize)) return false
            emit(NavigationMapEvent.Started(request))
            return true
        }

        override fun convertGps(point: NavigationTarget) =
            point.copy(latitude = point.latitude + 0.01, coordinateSystem = NavigationCoordinateSystem.GCJ02)
    }

    private val main = Dispatcher()
    private val trip = NavigationTrip(NavigationTarget("车站", 31.1, 121.1))
    private var location: NavigationTarget? = NavigationTarget("起点", 31.2, 121.2)
    private var refreshes = 0
    private var state = NavigationRuntimeUi()
    private lateinit var map: MapAdapter
    private val samples = mutableListOf<NavigationOperationSample>()
    private val runtime = NavigationRuntime(
        main, { true }, { MapAdapter(it).also { adapter -> map = adapter } }, "key",
        { location }, { refreshes++ }, { state = it }, { { samples.add(it) } },
    )

    private val journal = object : MapStartJournal {
        var saved: PendingMapStart? = null
        var writable = true
        var onWrite: (PendingMapStart?) -> Unit = {}
        override fun read() = saved
        override fun write(value: PendingMapStart?): Boolean {
            onWrite(value)
            if (!writable) return false
            saved = value
            return true
        }
    }
    private val uris = mutableListOf<String>()
    private fun newRuntime(factory: ((NavigationMapEvent) -> Unit) -> MapAdapter = ::MapAdapter) =
        NavigationRuntime(
            main, { true }, { factory(it).also { adapter -> map = adapter } }, "key",
            { location }, { refreshes++ }, { state = it }, { { samples.add(it) } }, journal,
        ).apply { enableUnifiedNavigation { PreparedNavigationUri { uris.add(it) } }; enableEmbedded() }

    private class EditingMap(emit: (NavigationMapEvent) -> Unit) : MapAdapter(emit) {
        lateinit var preview: MapEdit
        lateinit var complete: (MapRoute?) -> Unit
        val commits = mutableListOf<MapEdit>()
        var crash = false
        var inlineFailure = false
        var reject = false
        override fun previewEdit(edit: MapEdit, done: (MapRoute?) -> Unit): Boolean {
            preview = edit
            complete = done
            return true
        }
        override fun commitEdit(edit: MapEdit, authorize: MapAuthorization): Boolean {
            if (!authorize()) return false
            commits += edit
            if (inlineFailure) emit(NavigationMapEvent.EditFailed(edit))
            if (crash) error("missing receipt")
            return !reject
        }
    }

    private val modified = trip.copy(waypoints = listOf(NavigationTarget("学校", 31.11, 121.11)))
    private val estimate = MapRoute("preview", 1500, 120, null)

    private inner class EditDialog(
        private val current: NavigationRuntime,
        remove: Boolean = false,
        transform: (NavigationTrip) -> NavigationTrip = { it },
    ) {
        var panel: NavigationPanel? = null
        var failures = 0
        private var pending: InTripEditing.Ticket? = null
        private var lookup: (suspend () -> String?)? = null
        private val editor = InTripEditing(
            active = { current.activeTrip() ?: current.externalTripKey() },
            remaining = current::editableTrip,
            publish = {
                panel = it
                if (pending != null && it != null) failures++
            },
            preview = { key, requested, done -> current.previewEdit(key, transform(requested), done) },
            commit = { ticket ->
                assertNull(pending)
                pending = ticket
                lookup = current.prepareEditVerification(ticket) { _, item -> item.place.evidenceRef == "proof" }
            },
            now = main::elapsedMs,
            external = { current.externalTripKey() != null },
        )

        init {
            if (remove) {
                editor.accept(editor.capture(), "删除学校", null)
            } else {
                val offer = Trip(Purpose.SEARCH, listOf(Stop("stop", "学校", listOf(
                    Place("school", "学校", Point(31.11, 121.11, Crs.GCJ02), evidenceRef = "proof"),
                ))), queryRef = "query")
                editor.accept(editor.capture(), "添加学校", offer)
            }
        }

        fun confirmWithoutVerification() {
            val shown = requireNotNull(panel)
            assertTrue(editor.presented(shown))
            editor.click(shown, requireNotNull(shown.confirm))
            assertNotNull(pending)
        }

        fun confirm(): String {
            confirmWithoutVerification()
            return requireNotNull(verify())
        }

        fun verify() = kotlinx.coroutines.runBlocking { lookup?.invoke() }

        fun verifyOn(restored: NavigationRuntime) = kotlinx.coroutines.runBlocking {
            restored.prepareEditVerification(requireNotNull(pending)) { _, _ -> error("stale lookup") }()
        }
    }

    private fun NavigationRuntime.driving(id: String = "one"): String {
        map.emit(NavigationMapEvent.Started(launch(this, id)))
        assertNull(editableTrip())
        val active = requireNotNull(state.snapshot.active)
        map.emit(NavigationMapEvent.Progress(MapProgress(active.identity, main.now, 999, 99, true)))
        assertEquals(trip, editableTrip())
        return requireNotNull(activeTrip())
    }

    @Test fun onlyExactConfirmedPreviewCanSubmitOnceAndOnlyMatchingReceiptUpdatesItinerary() {
        val current = newRuntime(::EditingMap)
        val key = current.driving()
        val adapter = map as EditingMap
        val wrong = EditDialog(current) { it.copy(destination = modified.waypoints.single()) }
        adapter.complete(estimate)
        wrong.confirm()
        assertTrue(adapter.commits.isEmpty())
        val editDialog = EditDialog(current)
        adapter.complete(estimate)
        assertTrue(editDialog.confirm().contains("等待"))
        assertNull(editDialog.verify())
        val edit = adapter.commits.single()
        assertNull(current.editableTrip())
        assertEquals(trip, state.snapshot.active?.trip)
        map.emit(NavigationMapEvent.EditApplied(edit.copy(request = edit.request.copy(id = "other")), "new"))
        map.emit(NavigationMapEvent.EditApplied(edit, edit.previous.pathId))
        assertEquals(key, current.activeTrip())
        map.emit(NavigationMapEvent.EditApplied(edit, "new"))
        val active = requireNotNull(state.snapshot.active)
        assertEquals(modified, active.trip)
        assertNotEquals(key, current.activeTrip())
        assertEquals("new", active.identity.pathId)
        map.emit(NavigationMapEvent.WaypointsPassed(active.identity, 1))
        map.emit(NavigationMapEvent.Progress(MapProgress(requireNotNull(state.snapshot.active).identity, 0, 99, 9, true)))
        assertEquals(trip, current.editableTrip())
        assertEquals(1, map.starts)
        assertTrue(map.stops.isEmpty() && uris.isEmpty())
    }

    @Test fun yawInvalidatesConfirmationBeforeNewPathEvenIfOldProgressReturns() {
        val current = newRuntime(::EditingMap)
        current.driving()
        val adapter = map as EditingMap
        val dialog = EditDialog(current)
        adapter.complete(estimate)
        val identity = requireNotNull(state.snapshot.active).identity
        adapter.emit(NavigationMapEvent.RouteUnverified(identity))
        assertNull(current.editableTrip())
        main.advance(1)
        adapter.emit(NavigationMapEvent.Progress(MapProgress(identity, main.now, 999, 99, true)))
        assertEquals(trip, current.editableTrip())
        assertTrue(dialog.confirm().contains("重新预览"))
        assertTrue(adapter.commits.isEmpty())
    }

    @Test fun timedOutEditAfterDetourRequiresProofOnTheCurrentRevision() {
        val current = newRuntime(::EditingMap)
        current.driving()
        val adapter = map as EditingMap
        val dialog = EditDialog(current)
        adapter.complete(estimate)
        dialog.confirm()
        val edit = adapter.commits.single()
        main.advance(12_001)
        adapter.emit(NavigationMapEvent.RouteChanged(edit.previous, "detour"))
        val now = requireNotNull(state.snapshot.active).identity
        adapter.emit(NavigationMapEvent.Progress(MapProgress(now, main.now, 888, 88, true)))
        adapter.emit(NavigationMapEvent.EditFailed(edit))
        adapter.emit(NavigationMapEvent.EditApplied(edit, "stale"))
        assertNull(current.editableTrip())
        assertEquals(now, state.snapshot.active?.identity)
        adapter.emit(NavigationMapEvent.EditApplied(edit, "verified", now))
        val verified = requireNotNull(state.snapshot.active)
        assertEquals("verified", verified.identity.pathId)
        assertNull(current.editableTrip())
        adapter.emit(NavigationMapEvent.Progress(MapProgress(verified.identity, main.now, 777, 77, true)))
        assertEquals(modified, current.editableTrip())
        assertEquals(1, adapter.commits.size)
    }

    @Test fun passageDuringCommitRequiresFreshRejectionAndCannotRestoreObsoleteDraft() {
        val current = newRuntime(::EditingMap)
        current.driving()
        val adapter = map as EditingMap
        val addition = EditDialog(current)
        adapter.complete(estimate)
        addition.confirm()
        adapter.emit(NavigationMapEvent.EditApplied(adapter.commits.single(), "edited"))
        val active = requireNotNull(state.snapshot.active)
        adapter.emit(NavigationMapEvent.Progress(MapProgress(active.identity, main.now, 999, 99, true)))
        requireNotNull(current.activeTrip())
        val removal = EditDialog(current, remove = true)
        adapter.complete(estimate)
        removal.confirm()
        val pending = adapter.commits.last()
        adapter.emit(NavigationMapEvent.WaypointsPassed(active.identity, 1))
        val passed = requireNotNull(state.snapshot.active)
        adapter.emit(NavigationMapEvent.Progress(MapProgress(passed.identity, main.now, 500, 50, true)))
        adapter.emit(NavigationMapEvent.EditFailed(pending))
        assertNull(current.editableTrip())
        adapter.emit(NavigationMapEvent.EditFailed(pending, passed.identity))
        assertEquals(trip, current.editableTrip())
        assertEquals(active.remainingWaypoints, passed.passedWaypoints)
        assertNull(removal.verify())
        assertNull(removal.panel, "Old draft must not be restored")
        assertEquals(2, adapter.commits.size)
    }

    @Test fun liveRecoveryRestoresOutstandingReceiptGuardButNeverRestoresAuthorization() {
        val first = newRuntime(::EditingMap)
        first.driving()
        val original = map as EditingMap
        val dialog = EditDialog(first)
        original.complete(estimate)
        dialog.confirm()
        val edit = original.commits.single()
        val active = requireNotNull(state.snapshot.active)
        first.close()
        val restored = newRuntime(::EditingMap)
        val adapter = map as EditingMap
        adapter.observed = MapObservation.Active(active.identity, active, edit)
        adapter.emit(NavigationMapEvent.Progress(MapProgress(active.identity, main.now, 900, 90, true)))
        assertNull(restored.editableTrip())
        assertEquals(active, state.snapshot.active)
        adapter.emit(NavigationMapEvent.EditFailed(edit))
        assertEquals(trip, restored.editableTrip())
        assertNull(dialog.verifyOn(restored))
        assertTrue(adapter.commits.isEmpty())
        assertEquals(0, adapter.starts)
    }

    @Test fun previewReceiptAtDeadlineCannotAuthorizeEditBeforeTimeoutCallbackRuns() {
        val current = newRuntime(::EditingMap)
        current.driving()
        val adapter = map as EditingMap
        val dialog = EditDialog(current)
        main.now += 12_000 // Simulate a delayed timer with still-fresh progress.
        adapter.complete(estimate)
        main.advance(0)
        assertTrue(requireNotNull(dialog.panel).prompt.contains("无法核对"))
        assertNull(dialog.panel?.confirm)
        assertNull(dialog.verify())
        assertTrue(adapter.commits.isEmpty())
    }

    @Test fun freshProgressAfterSleepCannotReviveExpiredEditConfirmation() {
        val current = newRuntime(::EditingMap)
        current.driving()
        val adapter = map as EditingMap
        val expired = EditDialog(current)
        adapter.complete(estimate)
        main.now += 60_000 // elapsedRealtime advances during sleep while Handler timers pause.
        val active = requireNotNull(state.snapshot.active)
        map.emit(NavigationMapEvent.Progress(MapProgress(active.identity, main.now, 500, 60, true)))
        assertEquals(trip, current.editableTrip())
        assertTrue(expired.confirm().contains("重新预览"))
        assertTrue(adapter.commits.isEmpty())

        val fresh = EditDialog(current)
        adapter.complete(estimate)
        main.advance(0)
        fresh.confirm()
        assertEquals(adapter.preview, adapter.commits.single())
    }

    @Test fun unsupportedMapAndStaleProgressNeverAuthorizeEdits() {
        val current = newRuntime()
        current.driving()
        val dialog = EditDialog(current)
        assertTrue(requireNotNull(dialog.panel).prompt.contains("无法核对"))
        assertNull(dialog.panel?.confirm)
        main.advance(30_001)
        assertNull(current.editableTrip())
        assertNull(dialog.verify())
    }

    @Test fun routeChangeRetiresOutstandingPreviewAndIgnoresLateResult() {
        val current = newRuntime(::EditingMap)
        val key = current.driving()
        val adapter = map as EditingMap
        val replies = mutableListOf<String?>()
        current.previewEdit(key, modified) { replies += it }
        map.emit(NavigationMapEvent.RouteChanged(adapter.preview.previous, "detour"))
        adapter.complete(estimate)
        assertEquals(listOf<String?>(null), replies)
        assertTrue(adapter.commits.isEmpty())
    }

    @Test fun exceptionDuringSubmissionDoesNotAuthorizeAnotherAttemptAfterTimeout() {
        val current = newRuntime(::EditingMap)
        current.driving()
        val adapter = map as EditingMap
        val dialog = EditDialog(current)
        adapter.complete(estimate)
        adapter.crash = true
        assertTrue(dialog.confirm().contains("未知"))
        main.advance(12_000)
        assertNull(current.editableTrip())
        assertNull(dialog.verify())
        assertEquals(1, adapter.commits.size)
        assertEquals(trip, state.snapshot.active?.trip)
    }

    @Test fun freshProgressValidPlace() = verifyAddition(fresh = true, verified = true)
    @Test fun freshProgressInvalidPlace() = verifyAddition(fresh = true, verified = false)
    @Test fun staleProgressValidPlace() = verifyAddition(fresh = false, verified = true)
    @Test fun staleProgressInvalidPlace() = verifyAddition(fresh = false, verified = false)
    @Test fun expiredConfirmationWithFreshProgress() = verifyAddition(true, true, delay = 30_000)
    @Test fun replacedIdenticalPreviewCannotUseEarlierConfirmation() = verifyAddition(true, true, replace = true)

    @Test fun mapPreviewExpiresBeforeLatePresentationConfirmation() = verifyAddition(true, true, lateDisplay = true)

    private fun verifyAddition(
        fresh: Boolean, verified: Boolean, delay: Long = 2_100, replace: Boolean = false, lateDisplay: Boolean = false,
    ) {
        val current = newRuntime(::EditingMap)
        val key = current.driving()
        val adapter = map as EditingMap
        var panel: NavigationPanel? = null
        val feedback = mutableListOf<String>()
        lateinit var resume: (Boolean) -> Unit
        val editing = InTripEditing(current::activeTrip, current::editableTrip, { panel = it }, current::previewEdit,
            { ticket ->
                assertEquals("proof", ticket.evidence.single().place.evidenceRef)
                assertTrue(ticket.pending())
                var valid = false
                val verify = current.prepareEditVerification(ticket) { _, _ -> valid }
                resume = { ok ->
                    valid = ok
                    kotlinx.coroutines.runBlocking { verify() }?.let { feedback.add(it) }
                }
            }, now = main::elapsedMs, activeRoute = { state.snapshot.active })
        fun refresh() {
            val active = requireNotNull(state.snapshot.active)
            map.emit(NavigationMapEvent.Progress(MapProgress(active.identity, main.now, 555, 66, true)))
        }
        fun confirm(afterSleep: Boolean = false): NavigationPanel {
            adapter.complete(estimate)
            if (afterSleep) {
                // Handler timers have not run, but the map preview has only two seconds left.
                main.now += 58_000
                refresh()
            }
            val shown = requireNotNull(panel)
            editing.presented(shown)
            editing.click(shown, requireNotNull(shown.confirm))
            assertNull(panel)
            return shown
        }
        val offer = Trip(Purpose.SEARCH, listOf(Stop("stop", "学校", listOf(
            Place("school", "学校", Point(31.11, 121.11, Crs.GCJ02), evidenceRef = "proof"),
        ))), queryRef = "query")
        main.advance(28_000)
        editing.accept(editing.capture(), "添加学校", offer)
        val original = confirm(lateDisplay)
        val first = resume
        if (lateDisplay) main.now += delay else main.advance(delay)
        if (fresh) refresh()
        assertEquals(key, current.activeTrip())
        assertEquals(fresh, current.editableTrip() != null)
        if (replace) {
            current.previewEdit(key, modified) { assertNotNull(it) }
            adapter.complete(estimate)
        }
        first(verified)
        first(!verified)
        val message = feedback.single()
        if (!fresh || !verified || delay >= 30_000 || replace || lateDisplay) {
            assertTrue(adapter.commits.isEmpty())
            assertTrue(message.contains(if (verified) "重新预览" else "未能核实地点"), message)
            val restored = requireNotNull(panel)
            assertNull(restored.confirm)
            refresh()
            assertNull(editing.click(original, original.confirm))
            first(true)
            assertEquals(1, feedback.size)
            editing.presented(restored)
            editing.accept(editing.capture(), "确认", null)
            assertTrue(adapter.commits.isEmpty())
            editing.accept(editing.capture(), "重新预览", null)
            assertEquals(modified, adapter.preview.request.trip)
            val retry = confirm()
            assertNotEquals(original.expectationId, retry.expectationId)
            first(true)
            first(false)
            assertNull(panel)
            assertEquals(1, feedback.size)
            assertTrue(adapter.commits.isEmpty())
            resume(true)
            resume(false)
            assertEquals(2, feedback.size)
        }
        assertTrue(feedback.last().contains("已提交"))
        assertEquals(modified, adapter.commits.single().request.trip)
        assertNull(panel)
    }

    @Test fun confirmedFailureRestoresTheEditedRouteAndEvidenceButRequiresAnotherPreview() {
        val current = newRuntime(::EditingMap)
        current.driving()
        val adapter = map as EditingMap
        var panel: NavigationPanel? = null
        lateinit var editing: InTripEditing
        editing = InTripEditing(current::activeTrip, current::editableTrip, { panel = it }, current::previewEdit,
            { ticket ->
                assertTrue(ticket.pending())
                assertEquals("proof", ticket.evidence.single().place.evidenceRef)
                val verify = current.prepareEditVerification(ticket) { _, _ -> true }
                kotlinx.coroutines.runBlocking { verify() }
            }, now = main::elapsedMs)
        val offer = Trip(Purpose.SEARCH, listOf(Stop("stop", "学校", listOf(
            Place("school", "学校", Point(31.11, 121.11, Crs.GCJ02), evidenceRef = "proof"),
        ))), queryRef = "query")
        editing.accept(editing.capture(), "添加学校", offer)
        adapter.complete(estimate)
        val original = requireNotNull(panel)
        editing.presented(original)
        editing.click(original, original.confirm)
        val first = adapter.commits.single()
        main.advance(12_000)
        assertNull(panel)
        assertNull(editing.accept(editing.capture(), "重新预览", null))
        map.emit(NavigationMapEvent.EditFailed(first))
        val restored = requireNotNull(panel)
        assertNull(restored.confirm)
        assertNull(editing.click(original, original.confirm))
        editing.presented(restored)
        editing.accept(editing.capture(), "确认", null)
        assertEquals(1, adapter.commits.size)
        editing.accept(editing.capture(), "重新预览", null)
        assertEquals(modified, adapter.preview.request.trip)
        assertNotEquals(first.request.id, adapter.preview.request.id)
        adapter.complete(estimate)
        val retry = requireNotNull(panel)
        map.emit(NavigationMapEvent.EditFailed(first))
        assertSame(retry, panel)
        editing.presented(retry)
        adapter.reject = true
        editing.click(retry, retry.confirm)
        assertEquals(2, adapter.commits.size)
        assertNull(requireNotNull(panel).confirm)
        assertEquals(trip, current.editableTrip())
    }

    @Test fun lateFailureCannotRestoreAClearedExpiredOrReplacedDraft() {
        for (reason in listOf("clear", "expiry", "route", "new draft")) {
            var key = "one"
            var now = 0L
            var panel: NavigationPanel? = null
            lateinit var pending: InTripEditing.Ticket
            val editing = InTripEditing({ key }, { modified }, { panel = it },
                { _, _, done -> done("新路线") }, { ticket -> pending = ticket }, now = { now })
            editing.accept(editing.capture(), "删除学校", null)
            val question = requireNotNull(panel)
            editing.presented(question)
            editing.click(question, requireNotNull(question.confirm))
            assertNull(panel)
            when (reason) {
                "clear" -> editing.clear()
                "expiry" -> now = 300_000
                "route" -> key = "two"
                "new draft" -> editing.accept(editing.capture(), "删除学校", null)
            }
            val before = panel
            assertFalse(pending.pending(), reason)
            val verify = runtime.prepareEditVerification(pending) { _, _ -> error("旧提交不可执行") }
            repeat(2) { assertNull(kotlinx.coroutines.runBlocking { verify() }, reason) }
            editing.submissionFailed(question.identity)
            assertSame(before, panel, reason)
        }
    }

    @Test fun inlineFailureWinsAndOldReceiptCannotCompleteRetry() {
        val current = newRuntime(::EditingMap)
        val key = current.driving()
        val adapter = map as EditingMap
        val first = EditDialog(current)
        adapter.complete(estimate)
        adapter.inlineFailure = true
        assertTrue(first.confirm().contains("失败"))
        assertEquals(1, first.failures)
        val old = adapter.commits.single()
        assertEquals(trip, current.editableTrip())
        adapter.inlineFailure = false
        val retry = EditDialog(current)
        adapter.complete(estimate)
        retry.confirm()
        main.advance(12_000)
        map.emit(NavigationMapEvent.EditApplied(old, "late"))
        map.emit(NavigationMapEvent.EditFailed(old))
        assertEquals(1, first.failures)
        assertNull(current.editableTrip())
        assertEquals(key, current.activeTrip())
        map.emit(NavigationMapEvent.EditApplied(adapter.commits.last(), "confirmed"))
        assertEquals(modified, state.snapshot.active?.trip)
    }

    @Test fun timedOutEditAndLateEventsAreIsolatedFromNextTripOnSamePath() {
        val current = newRuntime(::EditingMap)
        current.driving()
        val adapter = map as EditingMap
        val first = EditDialog(current)
        adapter.complete(estimate)
        first.confirm()
        val old = adapter.commits.single()
        main.advance(12_000)
        map.emit(NavigationMapEvent.Arrived(old.previous))
        val next = current.driving("two")
        val second = EditDialog(current)
        adapter.complete(estimate)
        second.confirm()
        map.emit(NavigationMapEvent.EditApplied(old, "late"))
        map.emit(NavigationMapEvent.EditFailed(old))
        map.emit(NavigationMapEvent.Arrived(old.previous))
        assertEquals(next, current.activeTrip())
        assertNull(current.editableTrip())
        assertEquals(2, adapter.commits.size)
        map.emit(NavigationMapEvent.EditFailed(adapter.commits.last()))
        assertEquals(trip, current.editableTrip())
    }

    @Test fun stopKeepsItsOriginalTargetWhenLateRouteEventsArrive() {
        val current = newRuntime(::EditingMap)
        val key = current.driving()
        val adapter = map as EditingMap
        val dialog = EditDialog(current)
        adapter.complete(estimate)
        dialog.confirm()
        val edit = adapter.commits.single()
        current.stopTrip(key)
        map.emit(NavigationMapEvent.RouteChanged(edit.previous, "detour"))
        map.emit(NavigationMapEvent.EditApplied(edit, "late"))
        map.emit(NavigationMapEvent.EditFailed(edit))
        main.advance(12_000)
        assertEquals(key, current.activeTrip())
        assertEquals(listOf(edit.previous), map.stops)
        map.emit(NavigationMapEvent.Arrived(edit.previous))
        assertNull(current.activeTrip())
        assertNull(journal.read())
    }

    @Test fun externalStopCannotReplaceStartingOrClosedTrip() {
        val current = newRuntime()
        launch(current)
        assertEquals("请在地图内确认并结束导航", current.stopExternalFromVoice())
        current.close()
        assertEquals("请在地图内确认并结束导航", current.stopExternalFromVoice())
    }

    @Test fun lateAndRepeatedReceiptsDoNotInflateLaunchMetrics() {
        val current = newRuntime()
        val start = launch(current)
        repeat(2) { map.emit(NavigationMapEvent.Started(start)) }
        assertFalse(current.dispatchStart("one", trip, "plan-one", "path") { true }.accepted)
        assertEquals(listOf("trip_authorization","sdk_submit"), samples.map { it.operation.name.lowercase() }
            .filter { it == "trip_authorization" || it.endsWith("_submit") })
        assertEquals(NavigationOutcome.SUCCEEDED, samples.single { it.operation.name == "SDK_SUBMIT" }.outcome)
    }

    private fun launch(current: NavigationRuntime, id: String = "one"): MapStart {
        val before = map.starts
        var delivered = 0
        current.planTrip(MapPlanRequest("plan-$id", trip, null, RoutePreference.DEFAULT)) {
            assertEquals("path", it?.single()?.id)
            delivered++
        }
        map.routes()
        map.routes()
        assertEquals(1, delivered)
        assertEquals(before, map.starts)
        assertEquals(NavigationActionStatus.PENDING, current.dispatchStart(id, trip, "plan-$id", "path") { true }.status)
        assertEquals(before + 1, map.starts)
        assertNull(state.snapshot.active)
        return map.start
    }

    @Test fun timeoutStopRebuildAndDuplicateStartedStopOnlyTheOriginal() {
        val first = newRuntime()
        val start = launch(first)
        main.advance(12_000)
        assertEquals(NavigationActionStatus.UNKNOWN, state.lastStart?.status)
        first.stopTrip(requireNotNull(first.activeTrip()))
        first.requestStop(state.snapshot)
        assertTrue(map.stops.isEmpty())
        first.reconcile()
        assertEquals(start, state.snapshot.starting)
        assertFalse(first.dispatchStart("two", trip, null, null) { true }.accepted)
        assertEquals(1, map.starts)
        first.close()
        assertFalse(map.closed, "An unresolved SDK must not be destroyed as if it had stopped")
        val restored = newRuntime()
        assertEquals(start, state.snapshot.starting)
        assertEquals(0, map.starts)
        assertFalse(restored.dispatchStart("three", trip, null, null) { true }.accepted)
        map.emit(NavigationMapEvent.Started(start.copy(tripId = "other")))
        map.emit(NavigationMapEvent.Started(start.copy(planId = "other")))
        map.emit(NavigationMapEvent.Started(start.copy(pathId = "other")))
        assertTrue(map.stops.isEmpty())
        repeat(2) { map.emit(NavigationMapEvent.Started(start)) }
        val actual = MapTripIdentity(start.tripId, 1, "path")
        assertEquals(listOf(actual), map.stops)
        assertEquals(actual, state.snapshot.active?.identity)
        assertEquals(NavigationActionStatus.STARTED, state.lastStart?.status)
        restored.close()
        newRuntime()
        map.emit(NavigationMapEvent.Started(start))
        assertTrue(map.stops.isEmpty())
        assertTrue(uris.isEmpty())
    }

    @Test fun exactStartFailureCancelsDeferredStopAndIgnoresLaterSuccess() {
        val current = newRuntime()
        val start = launch(current)
        current.requestStop(state.snapshot)
        map.emit(NavigationMapEvent.StartFailed(start.copy(pathId = "foreign")))
        assertEquals(start, state.snapshot.starting)
        map.emit(NavigationMapEvent.StartFailed(start))
        map.emit(NavigationMapEvent.Started(start))
        assertEquals(NavigationActionStatus.FAILED, state.lastStart?.status)
        assertTrue(map.stops.isEmpty())
        assertNull(current.activeTrip())
        assertNull(journal.read())
    }

    @Test fun onlyAnExactReconciliationCanResolveUncertaintyAndStop() {
        val current = newRuntime()
        val start = launch(current)
        map.observed = MapObservation.Active(MapTripIdentity("foreign", 1, "path"))
        main.advance(12_000)
        current.requestStop(state.snapshot)
        assertEquals(start, state.snapshot.starting)
        assertTrue(map.stops.isEmpty())
        val actual = MapTripIdentity(start.tripId, 1, start.pathId)
        map.observed = MapObservation.Active(actual)
        current.reconcile()
        current.reconcile()
        assertEquals(listOf(actual), map.stops)
        map.emit(NavigationMapEvent.Arrived(actual.copy(revision = 2)))
        assertNotNull(current.activeTrip())
        map.observed = MapObservation.NotStarted
        current.reconcile()
        assertNull(current.activeTrip())
        assertNull(journal.read())
    }

    @Test fun externalButtonsUseTheRenderedHandoffAndOnlyCommitOnePresentedPreview() {
        runtime.enableUnifiedNavigation { PreparedNavigationUri { uris.add(it) } }
        runtime.dispatchStart("original", modified, null, null) { true }
        val shown = state
        var panel: NavigationPanel? = null
        val editor = InTripEditing(
            active = runtime::externalTripKey, external = { runtime.externalTripKey() != null },
            remaining = runtime::editableTrip, now = runtime.elapsedMs,
            publish = { panel = it }, preview = runtime::previewEdit,
            commit = { ticket ->
                val verify = runtime.prepareEditVerification(ticket) { _, _ ->
                    error("Removing a stop does not add a place")
                }
                kotlinx.coroutines.runBlocking { verify() }
            },
        )
        val inputs = NavigationInputController({ panel = it }, { error("new task") }, editing = editor)
        fun press(action: ExternalRouteAction) = inputs.editExternalRoute(shown, action, runtime::forgetExternal)
        press(ExternalRouteAction.ADD)
        assertEquals(com.autovoice.navigation.Step.NEED_STOP, panel?.step)
        press(ExternalRouteAction.DELETE)
        val options = requireNotNull(panel)
        val id = options.options.single().first
        inputs.click(options, id)
        assertSame(options, panel)
        inputs.presented(options)
        inputs.click(options, id)
        val preview = requireNotNull(panel)
        assertEquals(com.autovoice.navigation.Step.CONFIRM_TRIP, preview.step)
        inputs.click(preview, preview.confirm)
        assertEquals(1, uris.size)
        inputs.presented(preview)
        inputs.click(preview, preview.confirm)
        inputs.click(preview, preview.confirm)
        assertEquals(trip, runtime.editableTrip())
        assertEquals(2, uris.size)
        assertNull(panel)
        for (action in ExternalRouteAction.entries) {
            assertTrue(press(action).contains("变化"))
            assertNull(panel)
            assertEquals(trip, runtime.editableTrip())
        }
        inputs.editExternalRoute(state, ExternalRouteAction.FORGET, runtime::forgetExternal)
        assertNull(runtime.externalTripKey())
        assertEquals(2, uris.size)
    }

    @Test fun externalReplanIsOneHandoffWithTheSameDestinationAndNoStop() {
        runtime.enableUnifiedNavigation { PreparedNavigationUri { uris.add(it) } }
        runtime.dispatchStart("original", trip, null, null) { true }
        val key = requireNotNull(runtime.externalTripKey())
        assertEquals(key, state.externalKey)
        assertEquals(trip, state.externalTrip)
        val points = modified.waypoints.toMutableList()
        val addition = EditDialog(runtime) { it.copy(waypoints = points) }
        points.clear()
        assertEquals(1, uris.size)
        assertEquals(trip, runtime.editableTrip())
        assertTrue(addition.confirm().contains("外部地图"))
        assertTrue(uris.last().startsWith("amapuri://route/plan?"))
        assertTrue(uris.last().contains("&vian=1&vialons=121.11&vialats=31.11"))
        assertEquals(modified, runtime.editableTrip())
        assertNull(state.snapshot.active)
        assertNull(runtime.activeTrip())
        val next = requireNotNull(runtime.externalTripKey())
        assertNotEquals(next, key)
        assertEquals(key.substringBefore(':'), next.substringBefore(':'))
        assertNull(addition.verify())
        runtime.previewEdit(key, trip) { assertNull(it) }
        assertEquals(2, uris.size)
        val removal = EditDialog(runtime, remove = true)
        removal.confirm()
        assertEquals(3, uris.size)
        assertEquals(uris.first(), uris.last())
        assertEquals(NavigationActionStatus.HANDED_OFF, state.lastStart?.status)
        assertFalse(samples.any { it.operation == NavigationOperation.STOP })
    }

    @Test fun externalPreviewRequiresExactTripAndExpiresDuringSleep() {
        runtime.enableUnifiedNavigation { PreparedNavigationUri { uris.add(it) } }
        runtime.dispatchStart("original", trip, null, null) { true }
        val key = requireNotNull(runtime.externalTripKey())
        val other = modified.copy(destination = location!!)
        val gps = modified.copy(waypoints = listOf(location!!.copy(coordinateSystem = NavigationCoordinateSystem.WGS84)))
        for (invalid in listOf(trip, other, gps, modified.copy(waypoints = List(5) { location!! }))) {
            runtime.previewEdit(key, invalid) { assertNull(it) }
        }
        val mismatch = EditDialog(runtime) { it.copy(waypoints = listOf(location!!)) }
        assertTrue(mismatch.confirm().contains("重新预览"))
        assertNull(mismatch.verify())
        val expired = EditDialog(runtime)
        main.now += 60_000
        assertTrue(expired.confirm().contains("重新预览"))
        val stale = EditDialog(runtime)
        stale.confirmWithoutVerification()
        runtime.dispatchStart("fresh", trip, null, null) { true }
        assertNull(stale.verify())
        runtime.forgetExternal(key)
        assertEquals(2, uris.size)
        assertEquals(trip, runtime.editableTrip())
        val newer = requireNotNull(runtime.externalTripKey())
        runtime.forgetExternal(newer)
        assertNull(runtime.externalTripKey())
        assertNull(state.externalTrip)
        assertEquals(2, uris.size)
    }

    @Test fun failedReplanKeepsThePreviousRecordButUnknownOutcomeCannotRetry() {
        runtime.enableUnifiedNavigation { PreparedNavigationUri {
            uris += it
            when (uris.size) {
                1 -> true
                2 -> false
                else -> error("unknown handoff")
            }
        } }
        runtime.dispatchStart("original", trip, null, null) { true }
        val key = requireNotNull(runtime.externalTripKey())
        val failed = EditDialog(runtime)
        failed.confirm()
        assertNull(failed.verify())
        assertEquals(1, failed.failures)
        assertEquals(2, uris.size)
        assertEquals(key, runtime.externalTripKey())
        assertEquals(trip, runtime.editableTrip())
        val unknown = EditDialog(runtime)
        unknown.confirm()
        assertEquals(0, unknown.failures)
        assertEquals(NavigationActionStatus.UNKNOWN, state.lastStart?.status)
        assertNull(runtime.externalTripKey())
        assertNull(runtime.editableTrip())
        assertNull(unknown.verify())
        assertEquals(3, uris.size)
    }

    @Test fun externalRecordExpiresAndCannotLeakIntoEmbeddedMode() {
        runtime.enableUnifiedNavigation { PreparedNavigationUri { uris.add(it) } }
        runtime.dispatchStart("original", trip, null, null) { true }
        main.advance(4 * 60 * 60 * 1000L)
        assertNull(runtime.externalTripKey())
        assertNull(runtime.editableTrip())
        assertNull(state.externalKey)
        runtime.dispatchStart("fresh", trip, null, null) { true }
        requireNotNull(runtime.externalTripKey())
        val stale = EditDialog(runtime)
        stale.confirmWithoutVerification()
        runtime.enableEmbedded()
        assertNull(runtime.externalTripKey())
        assertNull(state.externalTrip)
        assertNull(stale.verify())
        assertEquals(2, uris.size)
    }

    @Test fun uriIsAHandoffOnlyAndFailureCannotRetryTheSameOperation() {
        runtime.enableUnifiedNavigation { PreparedNavigationUri { uris.add(it); uris.size == 1 } }
        assertEquals(NavigationActionStatus.HANDED_OFF, runtime.dispatchStart("a", trip, null, null) { true }.status)
        assertEquals(NavigationOutcome.HANDED_OFF, samples.single { it.operation.name == "URI_SUBMIT" }.outcome)
        assertNull(runtime.activeTrip())
        assertNull(state.snapshot.active)
        assertFalse(runtime.dispatchStart("a", trip, null, null) { true }.accepted)
        assertEquals(NavigationActionStatus.FAILED, runtime.dispatchStart("b", trip, null, null) { true }.status)
        assertFalse(runtime.dispatchStart("b", trip, null, null) { true }.accepted)
        assertEquals(2, uris.size)
        assertTrue(uris.first().startsWith("androidamap://navi?"))
        assertFalse(runtime.dispatchStart("web", trip, "web", "path") { true }.accepted)
        assertEquals(2, uris.size)
    }

    @Test fun bothProvidersRequireBoundPlanAndIgnoreDuplicatesAndStopsForAnOldRevision() {
        for (factory in listOf(::MapAdapter, ::InlineMap)) {
            val current = newRuntime(factory)
            val request = MapPlanRequest("sdk", trip, null, RoutePreference.DEFAULT)
            current.planTrip(request) { assertEquals("path", it?.single()?.id) }
            map.routes()
            assertNull(current.mapCommand(null, "走第一条路线"))
            assertFalse(current.dispatchStart("web", trip, "web", "path") { true }.accepted)
            assertFalse(current.dispatchStart("stale", trip, "sdk", "path") { false }.accepted)
            assertFalse(current.dispatchStart("edited", trip.copy(destination = trip.destination.copy(name = "别处")),
                "sdk", "path") { true }.accepted)
            assertEquals(0, map.starts)
            val result = current.dispatchStart("go", trip, "sdk", "path") { true }
            if (map is InlineMap) assertEquals(NavigationActionStatus.STARTED, result.status)
            else assertEquals(NavigationActionStatus.PENDING, result.status)
            map.emit(NavigationMapEvent.Started(map.start))
            main.advance(12_000)
            assertEquals(NavigationActionStatus.STARTED, state.lastStart?.status)
            val original = requireNotNull(current.activeTrip())
            val identity = requireNotNull(state.snapshot.active?.identity)
            map.emit(NavigationMapEvent.RouteChanged(identity, "next"))
            current.stopTrip(original)
            assertTrue(map.stops.isEmpty())
            current.requestStop(state.snapshot)
            current.requestStop(state.snapshot)
            val newIdentity = MapTripIdentity(identity.tripId, 2, "next")
            assertEquals(listOf(newIdentity), map.stops)
            map.emit(NavigationMapEvent.Arrived(newIdentity))
            assertFalse(current.dispatchStart("go", trip, "sdk", "path") { true }.accepted)
            assertEquals(1, map.starts)
            current.close()
        }
        assertTrue(uris.isEmpty())
    }

    @Test fun journalReachesDeadline() = assertExpiredWrite(1)
    @Test fun journalCrossesDeadline() = assertExpiredWrite(5)
    @Test fun journalCleanupFailureBlocksNewOperations() = assertExpiredWrite(5, cleanupFails = true)

    private fun assertExpiredWrite(delayMs: Long, cleanupFails: Boolean = false) {
        val current = newRuntime()
        current.planTrip(MapPlanRequest("plan", trip, null, RoutePreference.DEFAULT)) { assertNotNull(it) }
        map.routes()
        main.now = 59_999
        journal.onWrite = { if (it != null) main.now += delayMs else journal.writable = !cleanupFails }
        val effects = NavigationEffects(current::dispatchStart, main::elapsedMs)
        val point = Place("A", "车站", Point(31.1, 121.1, Crs.GCJ02), evidenceRef = "synthetic")
        val op = com.autovoice.business.navigation.NavigationOperation(
            com.autovoice.business.api.TaskKey("i", "task", 3),
            Trip(Purpose.NAVIGATE, listOf(Stop("s", "车站", listOf(point), "A"))),
            com.autovoice.navigation.TripEffect.Start("one"),
            com.autovoice.navigation.RoutePlan("plan", listOf("path"), true, 60_000), "path", null)
        val result = effects.dispatch(op, trip) { true }
        assertEquals(0, map.starts)
        assertFalse(result.accepted)
        assertNull(state.snapshot.starting)
        assertEquals(NavigationOutcome.REJECTED, samples.single { it.operation == NavigationOperation.TRIP_AUTHORIZATION }.outcome)
        assertTrue(samples.none { it.operation == NavigationOperation.SDK_SUBMIT })
        assertFalse(current.dispatchStart("one", trip, "plan", "path") { true }.accepted)
        journal.writable = true
        if (cleanupFails) {
            assertEquals("one", journal.saved?.operationId)
            assertTrue(state.message.orEmpty().contains("未知"))
            assertFalse(current.dispatchStart("new", trip, "plan", "path") { true }.accepted)
        } else {
            assertNull(journal.saved)
            assertTrue(current.dispatchStart("new", trip, "plan", "path") { true }.accepted)
        }
    }

    @Test fun revokedLeaseDuringWriteRollsBackWithoutSubmitting() {
        val current = newRuntime()
        current.planTrip(MapPlanRequest("plan", trip, null, RoutePreference.DEFAULT)) { assertNotNull(it) }
        map.routes()
        var authorized = true
        journal.onWrite = { authorized = false }
        assertFalse(current.dispatchStart("lease", trip, "plan", "path") { authorized }.accepted)
        assertNull(journal.saved)
        assertEquals(0, map.starts)
        assertTrue(samples.none { it.operation == NavigationOperation.SDK_SUBMIT })
    }

    @Test fun failedRecoveryWritePreventsPhysicalLaunch() {
        val current = newRuntime()
        current.planTrip(MapPlanRequest("sdk", trip, null, RoutePreference.DEFAULT)) { }
        map.routes()
        journal.writable = false
        assertFalse(current.dispatchStart("go", trip, "sdk", "path") { true }.accepted)
        assertTrue(state.message.orEmpty().contains("未知"))
        assertNull(state.snapshot.starting)
        assertTrue(samples.none { it.operation == NavigationOperation.SDK_SUBMIT })
        assertEquals(0, map.starts)
        assertTrue(uris.isEmpty())
    }

    @Test fun localConversionUsesOnlyAvailableGpsConverter() {
        val point = trip.destination.copy(coordinateSystem = NavigationCoordinateSystem.WGS84)
        assertNull(runtime.convertGps(point))
        val current = newRuntime(::InlineMap)
        val converted = requireNotNull(current.convertGps(point))
        assertEquals(31.11, converted.latitude, 0.0001)
        assertEquals(NavigationCoordinateSystem.GCJ02, converted.coordinateSystem)
        assertNull(current.convertGps(converted))
    }

    @Test fun uncertainStartRecoveredBeforeSdkSetupAlsoBlocksUriAndAnOldOperationCannotReplay() {
        val first = newRuntime()
        val start = launch(first)
        first.close()
        val recovered = NavigationRuntime(
            main, { true }, { MapAdapter(it).also { adapter -> map = adapter } }, "key",
            { location }, { }, { state = it }, { null }, journal,
        )
        recovered.enableUnifiedNavigation { PreparedNavigationUri { uris.add(it) } }
        assertFalse(recovered.dispatchStart("different", trip, null, null) { true }.accepted)
        recovered.enableEmbedded()
        map.observed = MapObservation.NotStarted
        recovered.reconcile()
        assertNull(recovered.activeTrip())
        map.emit(NavigationMapEvent.Started(start))
        assertNull(recovered.activeTrip())
        recovered.planTrip(MapPlanRequest("retry", trip, null, RoutePreference.DEFAULT)) { }
        map.routes()
        assertFalse(recovered.dispatchStart("one", trip, "retry", "path") { true }.accepted)
        assertEquals(0, map.starts)
        assertTrue(uris.isEmpty())
    }

    @Test fun previewDoesNotLaunchGuidanceOrAcceptStaleRouteChoice() {
        val current = newRuntime()
        current.planTrip(MapPlanRequest("preview", trip, null, RoutePreference.LESS_TOLLS)) {}
        map.routes()
        assertEquals(RoutePreference.LESS_TOLLS, map.plan.preference)
        assertNull(state.snapshot.plan)
        assertEquals("约3分钟 · 1.2公里 · 收费未知", current.routeSummary("preview", "path"))
        assertNull(current.routeSummary("preview", "other"))
        for (phrase in listOf("选择第一条路线", "按此目的地开始", "不要按此目的地开始", "别走最快的路线", "少收费")) {
            assertNull(current.mapCommand(null, phrase), phrase)
        }
        current.planTrip(MapPlanRequest("replacement", trip, null, RoutePreference.DEFAULT)) {}
        map.emit(NavigationMapEvent.Routes("replacement", listOf(MapRoute("path", 800, 40, 2.0))))
        assertNull(current.routeSummary("preview", "path"))
        assertEquals(mapOf(("replacement" to "path") to "40秒 · 800米 · 收费约2元"), state.routeSummaries)
        assertEquals("40秒 · 800米 · 收费约2元", current.routeSummary("replacement", "path"))
        assertFalse(current.dispatchStart("stale", trip, "preview", "path") { true }.accepted)
        assertNull(state.snapshot.starting)
        assertEquals(0, map.starts)
    }

    @Test fun voiceControlRequiresTheCapturedTripAndStopWaitsForMapReceipt() {
        val current = newRuntime()
        val start = launch(current)
        map.emit(NavigationMapEvent.Started(start))
        val rendered = state.snapshot
        val original = requireNotNull(rendered.active).identity
        val captured = requireNotNull(current.activeTrip())
        assertTrue(state.showMap)
        assertNotNull(current.mapCommand(captured, "关闭导航播报"))
        assertTrue(map.stops.isEmpty())
        map.emit(NavigationMapEvent.RouteChanged(original, "new"))
        assertEquals("导航行程已变更", current.mapCommand(captured, "恢复导航语音"))
        assertEquals("导航行程已变更", current.requestStop(rendered))
        assertTrue(map.stops.isEmpty())
        val active = requireNotNull(state.snapshot.active).identity
        assertEquals("已发送结束请求，请在地图中确认", current.stopTrip(requireNotNull(current.activeTrip())))
        assertEquals(listOf(active), map.stops)
        assertEquals(active, state.snapshot.active?.identity)
        map.emit(NavigationMapEvent.Arrived(active))
        map.emit(NavigationMapEvent.Started(start))
        main.advance(60_000)
        assertFalse(state.showMap)
        assertNull(state.snapshot.active)
    }

    private val stations = listOf(MapAlongStop(NavigationTarget("沿途加油站", 31.13, 121.13)))

    private fun MapSearch.receipt(values: List<MapAlongStop>? = stations) =
        NavigationMapEvent.SearchResults(operationId, identity, values)

    @Test fun searchDeadlineAppliesEvenWhenHandlerSleepsAndOldTimersCannotClearNewResults() {
        val current = newRuntime()
        val key = current.driving()
        assertEquals("正在搜索沿途加油站", current.mapCommand(key, "沿途找个加油站"))
        val late = requireNotNull(current.currentSearch())
        main.now += 12_000
        map.emit(late.receipt())
        assertNull(state.snapshot.search)
        assertEquals(NavigationOutcome.TIMEOUT, samples.single { it.id == late.operationId }.outcome)
        current.search(MapAlongCategory.GAS)
        val first = requireNotNull(current.currentSearch())
        map.emit(first.receipt())
        main.advance(29_999)
        assertEquals(stations, current.currentSearch()?.results)
        main.now++
        assertNull(current.currentSearch())
        current.search(MapAlongCategory.GAS)
        val second = requireNotNull(current.currentSearch())
        map.emit(second.receipt())
        map.emit(first.receipt(emptyList()))
        main.advance(1)
        assertEquals(second.operationId, current.currentSearch()?.operationId)
        assertEquals(stations, current.currentSearch()?.results)
        main.advance(29_999)
        assertNull(state.snapshot.search)
        assertEquals(key, current.activeTrip())
    }

    @Test fun interruptionAndFailureNeverRestoreAnEarlierList() {
        val current = newRuntime()
        assertTrue(current.search(MapAlongCategory.FOOD).contains("没有可查询"))
        val key = current.driving()
        current.search(MapAlongCategory.GAS)
        val original = requireNotNull(current.currentSearch())
        current.search(MapAlongCategory.TOILET)
        val next = requireNotNull(current.currentSearch())
        map.emit(original.receipt())
        assertEquals(next, current.currentSearch())
        map.emit(next.receipt(null))
        assertEquals("暂未取得沿途地点", state.message)
        current.search(MapAlongCategory.FOOD)
        map.emit(requireNotNull(current.currentSearch()).receipt(emptyList()))
        assertTrue(state.message.orEmpty().contains("没有返回"))
        assertEquals("已放弃沿途搜索", current.mapCommand(key, "取消沿途搜索"))
        assertEquals("当前没有沿途搜索", current.mapCommand(key, "取消沿途搜索"))
        current.search(MapAlongCategory.CHARGING)
        val pending = requireNotNull(current.currentSearch())
        current.mapCommand(key, "确认结束导航")
        map.emit(pending.receipt())
        assertNull(state.snapshot.search)
        assertEquals(listOf(pending.identity), map.stops)
        assertEquals(listOf(NavigationOutcome.REJECTED, NavigationOutcome.CANCELLED, NavigationOutcome.FAILED,
            NavigationOutcome.NO_RESULTS, NavigationOutcome.CANCELLED),
            samples.filter { it.operation == NavigationOperation.SEARCH }.map { it.outcome })
    }

    @Test fun synchronousSearchReceiptWinsEvenWhenPortThenThrows() {
        val current = newRuntime { sink ->
            object : MapAdapter(sink) {
                override fun search(operationId: String, identity: MapTripIdentity, category: MapAlongCategory): Boolean {
                    if (category == MapAlongCategory.GAS) emit(NavigationMapEvent.SearchResults(operationId, identity, stations))
                    error("port disconnected")
                }
            }
        }
        current.driving()
        assertEquals("已取得沿途地点", current.search(MapAlongCategory.GAS))
        main.advance(12_000)
        assertEquals(stations, current.currentSearch()?.results)
        assertEquals("暂时无法读取剩余路线", current.search(MapAlongCategory.FOOD))
        assertNull(current.currentSearch())
    }

    @Test fun queuedVoiceActionsCannotOperateOnANewerSearchOrReroutedTrip() {
        val current = newRuntime()
        val key = current.driving()
        current.search(MapAlongCategory.GAS)
        val first = requireNotNull(current.currentSearch())
        main.isMain = false
        current.mapCommand(key, "取消沿途搜索")
        main.isMain = true
        current.search(MapAlongCategory.FOOD)
        val replacement = requireNotNull(current.currentSearch())
        main.drain()
        assertEquals(replacement, current.currentSearch())
        main.isMain = false
        current.mapCommand(key, "沿途找个加油站")
        current.stopTrip(key)
        main.isMain = true
        map.emit(NavigationMapEvent.RouteChanged(first.identity, "detour"))
        main.drain()
        assertTrue(map.stops.isEmpty())
        assertNull(current.currentSearch())
        assertNotEquals(key, current.activeTrip())
    }

    @Test fun commandsRequireActiveRouteAndArrivalEstimateRequiresFreshProgress() {
        val current = newRuntime()
        assertEquals("当前无法调整地图", current.mapCommand(null, "放大地图"))
        current.setMapVisible(true)
        assertFalse(state.showMap)
        val key = current.driving()
        assertTrue(current.mapCommand(key, "几点到").orEmpty().endsWith("到达"))
        current.setMapVisible(false)
        assertFalse(state.showMap)
        assertEquals("导航播报音量已设为百分之80", current.mapCommand(key, "导航音量设为80%"))
        assertEquals("导航播报音量已设为百分之70", current.mapCommand(key, "导航音量小一点"))
        assertTrue(current.mapCommand(key, "导航音量到101").orEmpty().contains("请输入"))
        for (phrase in listOf("切换路况图", "切换卫星图", "显示普通地图")) {
            assertEquals("已发送地图操作", current.mapCommand(key, phrase))
        }
        assertTrue(current.mapCommand(key, "清除导航记录").orEmpty().contains("没有保存"))
        main.advance(30_001)
        assertEquals("当前无法确认预计到达时间", current.mapCommand(key, "预计几点到"))
        current.previewEdit(key, modified) { assertNull(it) }
        assertTrue(map.stops.isEmpty())
    }

    @Test fun refusedPresentationCallsReturnFailuresWithoutChangingTrip() {
        val current = newRuntime { sink ->
            object : MapAdapter(sink) {
                override fun applyView(action: MapViewAction) = false
                override fun setGuidanceMuted(muted: Boolean) = false
                override fun setGuidanceVolume(volume: Float) = false
            }
        }
        val key = current.driving()
        for (phrase in listOf("导航静音", "导航声音小一点", "关闭路况")) {
            assertTrue(current.mapCommand(key, phrase).orEmpty().contains("无法调整"))
        }
        assertEquals(key, current.activeTrip())
        assertEquals(3, samples.count { it.outcome == NavigationOutcome.FAILED })
    }

    @Test fun emptyRouteResponseAndRevokedQueuedStartNeverLaunchSdk() {
        val current = newRuntime()
        var failures = 0
        current.planTrip(MapPlanRequest("empty", trip, null, RoutePreference.DEFAULT)) { if (it == null) failures++ }
        map.emit(NavigationMapEvent.Routes("empty", emptyList()))
        assertEquals(1, failures)
        current.planTrip(MapPlanRequest("plan", trip, null, RoutePreference.DEFAULT)) { }
        map.routes()
        var valid = true
        main.isMain = false
        assertEquals(NavigationActionStatus.PENDING, current.dispatchStart("one", trip, "plan", "path") { valid }.status)
        valid = false
        main.drain()
        assertNull(current.activeTrip())
        assertEquals(0, map.starts)
        assertFalse(current.dispatchStart("one", trip, "plan", "path") { true }.accepted)
    }

    @Test fun explicitStartRejectionAndMissingReceiptHaveDifferentRecoveryRules() {
        val current = newRuntime { sink ->
            object : MapAdapter(sink) {
                override fun start(request: MapStart, authorize: MapAuthorization): Boolean {
                    if (!super.start(request, authorize)) return false
                    if (starts == 1) return false
                    error("response lost")
                }
            }
        }
        fun attempt(id: String): NavigationActionStatus {
            current.planTrip(MapPlanRequest(id, trip, null, RoutePreference.DEFAULT)) {}
            map.routes()
            return current.dispatchStart(id, trip, id, "path") { true }.status
        }
        assertEquals(NavigationActionStatus.FAILED, attempt("refused"))
        assertNull(journal.saved)
        assertEquals(NavigationActionStatus.UNKNOWN, attempt("unknown"))
        assertEquals("unknown", journal.saved?.operationId)
        assertFalse(current.dispatchStart("another", trip, null, null) { true }.accepted)
        assertEquals(2, map.starts)
        assertTrue(uris.isEmpty())
    }

    @Test fun externalHandoffExceptionBlocksAutomaticRetries() {
        runtime.enableUnifiedNavigation { PreparedNavigationUri { uris.add(it); error("handoff unknown") } }
        assertEquals(NavigationActionStatus.UNKNOWN, runtime.dispatchStart("one", trip, null, null) { true }.status)
        assertFalse(runtime.dispatchStart("another", trip, null, null) { true }.accepted)
        assertEquals(1, uris.size)
    }

    @Test fun replacedPlanRejectsDelayedRoutes() {
        val current = newRuntime()
        val results = mutableListOf<List<MapRoute>?>()
        current.planTrip(MapPlanRequest("old", trip, null, RoutePreference.DEFAULT)) { results.add(it) }
        current.planTrip(MapPlanRequest("new", trip, null, RoutePreference.DEFAULT)) { results.add(it) }
        map.emit(NavigationMapEvent.Routes("old", listOf(MapRoute("old", 20, 10, null))))
        assertEquals(1, results.size)
        assertNull(results.first())
        map.routes()
        main.advance(60_000)
        assertEquals(2, results.size)
        assertEquals("path", results.last()?.single()?.id)
        assertEquals(0, map.starts)
    }

    @Test fun timeoutAndMissingPositionAreDistinctAndCloseClearsTimers() {
        val current = newRuntime()
        val origin = location
        val request = MapPlanRequest("plan", trip, null, RoutePreference.DEFAULT)
        var failures = 0
        fun plan() = current.planTrip(request) { assertNull(it); failures++ }
        location = null
        plan()
        assertEquals(1, refreshes)
        assertEquals(1, failures)
        location = origin
        plan()
        assertEquals(1, failures)
        main.advance(12_000)
        assertEquals(2, failures)
        map.routes()
        assertEquals(0, map.starts)
        plan()
        current.close()
        assertTrue(main.timers.isEmpty())
        assertTrue(map.closed)
        assertEquals(3, failures)
        plan()
        assertEquals(4, failures)
    }

    @Test fun latePlanCannotBeatDelayedTimer() {
        val current = newRuntime()
        val replies = mutableListOf<List<MapRoute>?>()
        current.planTrip(MapPlanRequest("plan", trip, null, RoutePreference.DEFAULT)) { replies.add(it) }
        main.now += 12_001
        map.routes()
        main.advance(0)
        assertEquals(listOf<List<MapRoute>?>(null), replies)
    }

    @Test fun permissionLostDuringJournalWrite() {
        var permission = true
        val current = NavigationRuntime(
            main, { permission }, { MapAdapter(it).also { adapter -> map = adapter } }, "key",
            { location }, { refreshes++ }, { state = it }, { { samples.add(it) } }, journal,
        ).apply { enableUnifiedNavigation { PreparedNavigationUri { uris.add(it) } }; enableEmbedded() }
        current.planTrip(MapPlanRequest("plan", trip, null, RoutePreference.DEFAULT)) { assertNotNull(it) }
        map.routes()
        journal.onWrite = { if (it != null) permission = false }
        val status = current.dispatchStart("lease", trip, "plan", "path") { true }.status
        assertEquals(NavigationActionStatus.FAILED, status)
        assertNull(journal.saved)
        assertTrue(samples.none { it.operation == NavigationOperation.SDK_SUBMIT })
        assertFalse(permission)
        assertEquals(0, map.starts)
    }

    @Test fun uriExpiryDuringAuthorizationReport() {
        val current = NavigationRuntime(
            main, { true }, { null }, "", { location }, {}, { state = it },
            { { event -> samples.add(event); if (event.operation == NavigationOperation.TRIP_AUTHORIZATION) main.now += 5 } }
        ).apply { enableUnifiedNavigation { PreparedNavigationUri { uris.add(it) } } }
        main.now = 59999
        val effects = NavigationEffects(current::dispatchStart, main::elapsedMs)
        val point = Place("A", "车站", Point(31.1, 121.1, Crs.GCJ02), evidenceRef = "synthetic")
        val op = com.autovoice.business.navigation.NavigationOperation(
            com.autovoice.business.api.TaskKey("i", "task", 3),
            Trip(Purpose.NAVIGATE, listOf(Stop("s", "车站", listOf(point), "A"))),
            com.autovoice.navigation.TripEffect.Start("one"), null, null, null,
        )
        val result = effects.dispatch(op, trip) { main.now < 60000 }
        assertFalse(result.accepted)
        assertTrue(samples.none { it.operation == NavigationOperation.URI_SUBMIT })
        assertTrue(main.now >= 60000)
        assertTrue(uris.isEmpty())
    }

    @Test fun sdkPermissionExceptionAndCleanupExceptionBlockFurtherLaunches() {
        var revoked = false
        val current = NavigationRuntime(
            main, { if (revoked) throw SecurityException() else true },
            { MapAdapter(it).also { adapter -> map = adapter } }, "key",
            { location }, {}, { state = it }, { { samples.add(it) } }, journal,
        ).apply { enableUnifiedNavigation { PreparedNavigationUri { uris.add(it) } }; enableEmbedded() }
        current.planTrip(MapPlanRequest("plan", trip, null, RoutePreference.DEFAULT)) { assertNotNull(it) }
        map.routes()
        journal.onWrite = { if (it != null) revoked = true else error("cleanup") }
        assertFalse(current.dispatchStart("first", trip, "plan", "path") { true }.accepted)
        revoked = false
        journal.onWrite = {}
        assertFalse(current.dispatchStart("other", trip, "plan", "path") { true }.accepted)
        assertEquals("first", journal.saved?.operationId)
        assertNull(state.snapshot.starting)
        assertTrue(state.message.orEmpty().contains("未知"))
        assertEquals(0, map.starts)
        assertTrue(samples.none { it.operation == NavigationOperation.SDK_SUBMIT })
    }

    @Test fun journalReentryCannotLaunchOrConfirmBeforeSubmission() {
        val current = newRuntime()
        current.planTrip(MapPlanRequest("plan", trip, null, RoutePreference.DEFAULT)) { assertNotNull(it) }
        map.routes()
        var nested: NavigationActionResult? = null
        journal.onWrite = { record ->
            if (record != null) {
                nested = current.dispatchStart("nested", trip, "plan", "path") { true }
                map.emit(NavigationMapEvent.Started(record.start))
            }
        }
        assertEquals(NavigationActionStatus.PENDING, current.dispatchStart("first", trip, "plan", "path") { true }.status)
        assertEquals(NavigationActionStatus.FAILED, nested?.status)
        assertNull(state.snapshot.active)
        assertEquals(1, map.starts)
        map.emit(NavigationMapEvent.Started(map.start))
        assertEquals(map.start.tripId, state.snapshot.active?.identity?.tripId)
        assertEquals(1, samples.count { it.operation == NavigationOperation.SDK_SUBMIT })
    }

    @Test fun journalCloseDiscardsTheReservedStart() {
        val current = newRuntime()
        current.planTrip(MapPlanRequest("plan", trip, null, RoutePreference.DEFAULT)) { assertNotNull(it) }
        map.routes()
        journal.onWrite = { if (it != null) current.close() }
        assertFalse(current.dispatchStart("closed", trip, "plan", "path") { true }.accepted)
        assertNull(journal.saved)
        assertTrue(map.closed)
        assertEquals(0, map.starts)
    }

    private fun externalRuntime(onAuthorization: () -> Unit) = NavigationRuntime(
        main, { true }, { MapAdapter(it).also { adapter -> map = adapter } }, "key",
        { location }, {}, { state = it }, {
            { sample ->
                samples.add(sample)
                if (sample.operation == NavigationOperation.TRIP_AUTHORIZATION) onAuthorization()
            }
        },
    ).apply { enableUnifiedNavigation { PreparedNavigationUri { uris.add(it) } } }

    @Test fun authorizationEnablingSdkCancelsExternalLaunch() {
        lateinit var current: NavigationRuntime
        current = externalRuntime { current.enableEmbedded() }
        assertFalse(current.dispatchStart("first", trip, null, null) { true }.accepted)
        assertTrue(current.embeddedAvailable)
        assertTrue(uris.isEmpty())
        assertEquals(0, map.starts)
        assertTrue(samples.none { it.operation == NavigationOperation.URI_SUBMIT })
    }

    @Test fun authorizationReentryCannotOpenTwiceAndThrowingLeaseReleasesLane() {
        lateinit var current: NavigationRuntime
        val nested = mutableListOf<NavigationActionResult>()
        current = externalRuntime {
            nested += current.dispatchStart("nested-" + nested.size, trip, null, null) { true }
        }
        assertFalse(current.dispatchStart("revoked", trip, null, null) {
            if (nested.isNotEmpty()) error("retired") else true
        }.accepted)
        assertTrue(uris.isEmpty())
        assertEquals(NavigationActionStatus.HANDED_OFF, current.dispatchStart("fresh", trip, null, null) { true }.status)
        assertEquals(2, nested.size)
        assertTrue(nested.none { it.accepted })
        assertEquals(1, uris.size)
        assertEquals(1, samples.count { it.operation == NavigationOperation.URI_SUBMIT })
    }

    @Test fun externalEditPreviewCanExpireDuringAuthorizationReport() {
        val current = externalRuntime { if (uris.isNotEmpty()) main.now += 60_000 }
        current.dispatchStart("original", trip, null, null) { true }
        val before = requireNotNull(current.externalTripKey())
        val dialog = EditDialog(current)
        dialog.confirm()
        assertEquals(1, dialog.failures)
        assertEquals(before, current.externalTripKey())
        assertEquals(1, uris.size)
    }
}
