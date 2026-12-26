package com.autovoice.business.navigation

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class NavigationEditCoordinatorTest {
    private val session = NavigationRouteSession { 0L }
    private val trip = NavigationTrip(NavigationTarget("旧终点", 30.0, 120.0))
    private val next = NavigationTrip(NavigationTarget("新终点", 31.0, 121.0))
    private val identity = MapTripIdentity("trip", 1, "original")
    private val timers = mutableListOf<Runnable>()
    private var last: String? = null
    private var submitted: MapEdit? = null
    private var now = 0L
    private var onPermission: () -> Unit = {}
    private var onPrepare: () -> Unit = {}
    private var synchronous = false
    private var failures = 0
    private val scheduler = object : EditScheduler {
        override fun elapsedMs() = now
        override fun isMainThread() = true
        override fun postDelayed(task: Runnable, delayMs: Long) { timers.add(task) }
        override fun dispatch(onClosed: () -> Unit, action: () -> Unit) = action()
    }
    private val adapter = object : NavigationMapPort {
        override fun previewEdit(edit: MapEdit, done: (MapRoute?) -> Unit): Boolean {
            done(MapRoute("preview", 10, 20, null))
            return true
        }
        override fun commitEdit(edit: MapEdit, authorize: MapAuthorization): Boolean {
            onPrepare()
            if (!authorize()) return false
            submitted = edit
            if (synchronous) applyReceipt(edit)
            return !synchronous
        }
        override fun plan(request: MapPlanRequest) = false
        override fun start(request: MapStart, authorize: MapAuthorization) = false
        override fun stop(operationId: String, identity: MapTripIdentity) = false
        override fun search(operationId: String, identity: MapTripIdentity, category: MapAlongCategory) = false
        override fun setGuidanceMuted(muted: Boolean) = false
        override fun setGuidanceVolume(volume: Float) = false
        override fun applyView(action: MapViewAction) = false
        override fun close() {}
    }
    private val edits = NavigationEditCoordinator(
        session, scheduler, { adapter }, { trip.destination }, { onPermission(); true }, { "key" },
        { session.snapshot.active?.trip }, { null }, { false }, { _, _, _ -> error("unexpected handoff") },
        { last = it }, { last }, Int::toString, Int::toString,
    )

    init {
        val start = MapStart("trip", "plan", "original")
        session.restoreStart(start)
        check(session.started(start, identity, MapActiveTrip(identity, trip)))
        edits.previewEdit("key", next) { assertNotNull(it) }
    }

    private fun applyReceipt(edit: MapEdit) {
        edits.applied(NavigationMapEvent.EditApplied(edit, "changed")) {}
    }

    @Test fun permissionReturnsExactlyAtPreviewDeadline() {
        now = 59_999
        onPermission = { now++ }
        edits.commitEdit("key", next) { failures++ }
        assertEquals(1, failures)
        assertNull(submitted)
        assertFalse(edits.pending)
        assertTrue(edits.commitEdit("key", next).contains("重新预览"))
    }

    @Test fun preparationConsumesLastMillisecondOfTaskGrantBeforePreviewExpires() {
        now = 999
        onPrepare = { now++ }
        val ticket = InTripEditing.Ticket({ true }, { now < 1_000 }) { _, submit -> submit { failures++ } }
        edits.editVerification("key", next, ticket)(true)
        assertNull(submitted)
        assertFalse(edits.pending)
        assertEquals(1, failures)
    }

    @Test fun permissionCallbackCanInvalidateEvenAnIdenticalRoute() {
        onPermission = edits::invalidatePreview
        edits.commitEdit("key", next) { failures++ }
        assertEquals(1, failures)
        assertNull(submitted)
    }

    @Test fun lateReceiptAfterTimeoutWinsOnlyOnce() {
        edits.commitEdit("key", next) { failures++ }
        timers.forEach { it.run() }
        assertEquals(NavigationEditCoordinator.UNKNOWN_EDIT, last)
        val edit = requireNotNull(submitted)
        edits.failed(NavigationMapEvent.EditFailed(edit.copy(previous = identity.copy(revision = 2))))
        assertTrue(edits.pending)
        applyReceipt(edit)
        edits.failed(NavigationMapEvent.EditFailed(edit))
        assertFalse(edits.pending)
        assertEquals(next, session.snapshot.active?.trip)
        assertEquals(0, failures)
    }

    @Test fun synchronousSuccessWinsOverReturnAndPreviewIsConsumed() {
        synchronous = true
        assertEquals("已确认改线", edits.commitEdit("key", next) { failures++ })
        assertEquals("行程或预览已变更，请重新预览", edits.commitEdit("key", next) { failures++ })
        assertEquals(0, failures)
        assertFalse(edits.pending)
    }

    @Test fun routeChangeDuringVerificationRejectsSubmission() {
        val ticket = InTripEditing.Ticket({ true }) { _, submit -> submit { failures++ } }
        val finish = edits.editVerification("key", next, ticket)
        assertTrue(session.changeRoute(identity, "another"))
        finish(true)
        assertEquals(1, failures)
        assertNull(submitted)
    }
}
