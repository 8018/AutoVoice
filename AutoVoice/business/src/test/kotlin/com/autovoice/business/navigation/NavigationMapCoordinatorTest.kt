package com.autovoice.business.navigation

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Exercise the business coordinator without Android, including callbacks on the owner's lane. */
class NavigationMapCoordinatorTest {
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

    private class MapAdapter(val emit: (NavigationMapEvent) -> Unit) : NavigationMapPort {
        lateinit var plan: MapPlanRequest
        lateinit var start: MapStart
        var starts = 0
        var onPrepare: (MapStart) -> Unit = {}
        val stops = mutableListOf<MapTripIdentity>()
        var observed: MapObservation = MapObservation.Unknown
        override fun reconcile(start: MapStart) = observed
        override fun plan(request: MapPlanRequest): Boolean { plan = request; return true }
        override fun start(request: MapStart, authorize: MapAuthorization): Boolean {
            onPrepare(request)
            if (!authorize()) return false
            starts++
            start = request
            return true
        }
        override fun stop(operationId: String, identity: MapTripIdentity): Boolean {
            stops += identity
            return true
        }
        override fun search(operationId: String, identity: MapTripIdentity, category: MapAlongCategory) = true
        override fun setGuidanceMuted(muted: Boolean) = true
        override fun setGuidanceVolume(volume: Float) = true
        override fun applyView(action: MapViewAction) = true
        override fun close() = Unit
    }

    private val main = Dispatcher()
    private var permissionCheck: () -> Unit = {}
    private var authorized = true
    private var onRecord: (NavigationOperationSample) -> Unit = {}
    private val trip = NavigationTrip(NavigationTarget("车站", 31.1, 121.1))
    private val origin = NavigationTarget("起点", 31.1, 121.2)
    private lateinit var map: MapAdapter
    private var preparingUri: () -> Unit = {}
    private val opened = mutableListOf<String>()
    private val journal = object : MapStartStore {
        var saved: PendingMapStart? = null
        var onWrite: () -> Unit = {}
        var cleanup = true
        override fun read() = saved
        override fun write(value: PendingMapStart?): Boolean {
            if (value == null && !cleanup) return false
            saved = value
            if (value != null) onWrite()
            return true
        }
    }
    private val assistance = object : ExternalMapAssistance {
        override val enabled = false
        var recovery: ExternalRouteRestore? = null
        override fun requestStart(stops: List<String>, restore: ExternalRouteRestore?, valid: () -> Boolean): Boolean {
            recovery = restore
            return true
        }
        override fun requestStop(currentTarget: () -> Boolean) = "manual"
    }
    private val coordinator = object : NavigationMapCoordinator<MapAdapter>(
        main, { permissionCheck(); authorized }, { MapAdapter(it).also { adapter -> map = adapter } }, true,
        { origin }, {}, {}, { { onRecord(it) } }, journal, assistance, { _, _ -> "" }, { _, _ -> null }, { _, _ -> },
    ) {}.apply { enableUnifiedNavigation { preparingUri(); PreparedNavigationUri { opened.add(it) } } }

    private fun externalEdit() = EditConfirmation(
        coordinator::externalTripKey, coordinator::editableTrip, main::elapsedMs,
        coordinator::previewEdit, coordinator::prepareEditVerification, external = true,
    ).apply { add(origin) }

    private fun plan(id: String = "plan") {
        coordinator.enableEmbedded()
        val route = MapRoute("path", 1200, 130, null)
        var replies = 0
        coordinator.planTrip(MapPlanRequest(id, trip, null, RoutePreference.DEFAULT)) {
            replies++
            assertEquals(listOf(route), it)
        }
        assertEquals(origin, map.plan.origin)
        map.emit(NavigationMapEvent.Routes(map.plan.id, listOf(route)))
        assertEquals(1, replies)
        assertNotNull(coordinator.routeSummary(id, route.id))
        assertNull(coordinator.routeSummary("other", route.id))
    }

    @Test fun finalPermissionCheckTakesPastExpiry() {
        plan()
        main.now = 59_999
        permissionCheck = { if (journal.saved != null) main.now = 60_000 }
        var checkedAt = -1L
        val result = coordinator.dispatchStart("slow-permission", trip, "plan", "path") {
            checkedAt = main.now
            main.now < 60_000
        }
        assertEquals(60_000L, checkedAt)
        assertEquals(0, map.starts)
        assertNull(journal.saved)
        assertEquals(NavigationActionStatus.FAILED, result.status)
    }

    @Test fun sdkSelectionCanExpireLeaseAndReenterBeforeSubmission() {
        plan()
        main.now = 59_999
        val samples = mutableListOf<NavigationOperationSample>()
        onRecord = { samples += it }
        map.onPrepare = {
            map.emit(NavigationMapEvent.Started(it))
            map.observed = MapObservation.Active(MapTripIdentity(it.tripId, 1, it.pathId))
            coordinator.reconcile()
            main.now++
        }
        val result = coordinator.dispatchStart("selection", trip, "plan", "path") { main.now < 60_000 }
        assertFalse(result.accepted)
        assertEquals(0, map.starts)
        assertNull(journal.saved)
        assertNull(coordinator.activeTrip())
        assertTrue(samples.none { it.operation == MapOperation.SDK_SUBMIT })
        assertEquals(MapOutcome.REJECTED, samples.single { it.operation == MapOperation.TRIP_AUTHORIZATION }.outcome)
    }

    @Test fun uriPreparationConsumesFinalMillisecondOfBothInitialAndEditingGrants() {
        main.now = 59_999
        preparingUri = { main.now++ }
        assertFalse(coordinator.dispatchStart("initial", trip, null, null) { main.now < 60_000 }.accepted)
        assertTrue(opened.isEmpty())
        assertTrue(coordinator.dispatchStart("fresh", trip, null, null) { true }.accepted)
        val key = requireNotNull(coordinator.externalTripKey())
        val dialog = externalEdit()
        main.now += 30_000
        dialog.confirm()
        main.now += 29_999
        dialog.verify()
        assertEquals(1, dialog.failures)
        assertEquals(1, opened.size)
        assertEquals(key, coordinator.externalTripKey())
    }

    @Test fun cleanupFailureAfterSelectionKeepsOtherOperationsBlocked() {
        plan()
        journal.cleanup = false
        map.onPrepare = { authorized = false }
        assertFalse(coordinator.dispatchStart("stale", trip, "plan", "path") { true }.accepted)
        journal.cleanup = true
        authorized = true
        map.onPrepare = {}
        assertFalse(coordinator.dispatchStart("new", trip, "plan", "path") { true }.accepted)
        assertEquals("stale", journal.saved?.operationId)
        assertEquals(0, map.starts)
    }

    @Test fun redirectRestoreChecksItsOwnDeadlineAndCannotBeReplayed() {
        assertTrue(coordinator.dispatchStart("first", trip, null, null) { true }.accepted)
        val dialog = externalEdit()
        dialog.confirm()
        dialog.verify()
        val recovery = requireNotNull(assistance.recovery)
        assertFalse(recovery.reopen { false })
        assertFalse(recovery.reopen { true })
        assertEquals(2, opened.size)
    }

    @Test fun queuedLaunchRechecksPermissionAndRejectsReplayEvenAfterRegrant() {
        plan()
        main.isMain = false
        assertEquals(NavigationActionStatus.PENDING, coordinator.dispatchStart("queued", trip, "plan", "path") { true }.status)
        authorized = false
        main.drain()
        authorized = true
        assertFalse(coordinator.dispatchStart("queued", trip, "plan", "path") { true }.accepted)
        assertEquals(0, map.starts)
        assertNull(journal.saved)
        assertTrue(opened.isEmpty())
    }

    @Test fun revokedReservationIsClearedAndOnlyANewAuthorizationCanStart() {
        plan()
        journal.onWrite = { authorized = false }
        assertFalse(coordinator.dispatchStart("stale", trip, "plan", "path") { true }.accepted)
        assertNull(journal.saved)
        assertEquals(0, map.starts)
        authorized = true
        journal.onWrite = {}
        plan("replanned")
        assertTrue(coordinator.dispatchStart("fresh", trip, "replanned", "path") { true }.accepted)
        assertEquals(1, map.starts)
        map.emit(NavigationMapEvent.Started(map.start))
        val key = requireNotNull(coordinator.activeTrip())
        coordinator.setMapVisible(true)
        assertEquals("正在搜索沿途加油站", coordinator.mapCommand(key, "沿途找个加油站"))
        assertNotNull(coordinator.currentSearch())
        coordinator.cancelSearch(requireNotNull(coordinator.currentSearch()))
        assertNull(coordinator.currentSearch())
        coordinator.stopTrip("stale")
        assertTrue(map.stops.isEmpty())
        coordinator.stopTrip(key)
        assertEquals(1, map.stops.size)
        coordinator.close()
        assertFalse(coordinator.embeddedAvailable)
    }

    @Test fun externalRouteExpiresOnMonotonicClockAndCannotBeOpenedFromStaleQueue() {
        onRecord = { if (it.operation == MapOperation.TRIP_AUTHORIZATION) main.now++ }
        assertFalse(coordinator.dispatchStart("old", trip, null, null) { main.now < 1L }.accepted)
        assertTrue(opened.isEmpty())
        assertTrue(coordinator.dispatchStart("new", trip, null, null) { true }.accepted)
        val key = requireNotNull(coordinator.externalTripKey())
        coordinator.forgetExternal("wrong")
        assertEquals(key, coordinator.externalTripKey())
        main.advance(NavigationTiming.EXTERNAL_MEMORY_MS)
        assertNull(coordinator.externalTripKey())
        main.isMain = false
        coordinator.dispatchStart("queued", trip, null, null) { true }
        coordinator.close()
        main.drain()
        assertEquals(1, opened.size)
    }

    @Test fun staleCancellationMustNotCancelNewerSearch() {
        plan()
        assertTrue(coordinator.dispatchStart("fresh", trip, "plan", "path") { true }.accepted)
        map.emit(NavigationMapEvent.Started(map.start))
        val samples = mutableListOf<NavigationOperationSample>()
        onRecord = { samples += it }
        val key = requireNotNull(coordinator.activeTrip())
        coordinator.search(MapAlongCategory.GAS)
        val shown = requireNotNull(coordinator.currentSearch())
        val oldClick = { coordinator.cancelSearch(shown) }
        coordinator.mapCommand(key, "沿途找个加油站")
        val newer = requireNotNull(coordinator.currentSearch())
        assertNotEquals(shown.operationId, newer.operationId)
        oldClick()
        coordinator.cancelSearch(newer.copy(identity = newer.identity.copy(revision = 99)))
        assertEquals(newer, coordinator.currentSearch())
        assertTrue(samples.none { it.id == newer.operationId })
        coordinator.cancelSearch(newer)
        assertNull(coordinator.currentSearch())
        assertEquals(MapOutcome.CANCELLED, samples.single { it.id == newer.operationId }.outcome)
    }

    @Test fun externalMapRequiresPresentedConfirmationAndConsumesItOnce() {
        assertTrue(coordinator.dispatchStart("first", trip, null, null) { true }.accepted)
        val key = requireNotNull(coordinator.externalTripKey())
        val next = trip.copy(waypoints = listOf(origin))
        coordinator.previewEdit(key, next) { assertNotNull(it) }
        assertEquals(1, opened.size)
        assertEquals(trip, coordinator.editableTrip())

        val dialog = externalEdit()
        dialog.confirm(present = false)
        assertNull(dialog.verify())
        assertEquals(1, opened.size)
        dialog.confirm()
        assertNotNull(dialog.verify())
        assertNull(dialog.verify())
        assertEquals(1, dialog.lookups)
        assertEquals(2, opened.size)
        assertEquals(next, coordinator.editableTrip())
    }

    @Test fun replacementBeforeConfirmationCannotBorrowThePresentedPreview() {
        assertTrue(coordinator.dispatchStart("first", trip, null, null) { true }.accepted)
        val dialog = externalEdit()
        val key = requireNotNull(coordinator.externalTripKey())
        coordinator.previewEdit(key, trip.copy(waypoints = listOf(origin))) { assertNotNull(it) }
        dialog.confirm()
        assertTrue(dialog.verify()!!.contains("重新预览"))
        assertEquals(1, opened.size)
        assertEquals(trip, coordinator.editableTrip())
    }

    @Test fun reentrantVerificationCannotConsumeTheSameTicketTwice() {
        assertTrue(coordinator.dispatchStart("first", trip, null, null) { true }.accepted)
        val dialog = externalEdit()
        dialog.confirm()
        dialog.onLookup = {
            dialog.onLookup = {}
            assertNull(dialog.verify())
        }
        assertNotNull(dialog.verify())
        assertEquals(1, dialog.lookups)
        assertEquals(2, opened.size)
    }
}
