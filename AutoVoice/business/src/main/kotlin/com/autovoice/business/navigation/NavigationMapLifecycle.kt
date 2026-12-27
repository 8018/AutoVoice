package com.autovoice.business.navigation

import com.autovoice.business.navigation.NavigationEditCoordinator.Companion.UNKNOWN_EDIT
import com.autovoice.business.navigation.MapOutcome.*
import com.autovoice.business.navigation.MapOperation.STOP

enum class MapOperation {
    PLAN, START, STOP, SEARCH, CANCEL_SEARCH, MAP_VISIBILITY, MAP_CONTROL, AUDIO_MUTE, AUDIO_VOLUME,
    TRIP_REQUEST, TRIP_AUTHORIZATION, SDK_SUBMIT, URI_SUBMIT,
}

enum class MapOutcome {
    SUCCEEDED, ACCEPTED, HANDED_OFF, UNKNOWN, UNSUPPORTED, MISSING_LOCATION, FAILED, TIMEOUT, CANCELLED, NO_RESULTS, REJECTED,
}

interface MapStartStore {
    fun read(): PendingMapStart?
    fun write(value: PendingMapStart?): Boolean
}

interface MapOperationSink {
    fun claimLaunch(operationId: String): Boolean
    fun begin(operation: MapOperation): String
    fun finish(id: String?, outcome: MapOutcome)
}

interface MapTimer {
    fun elapsedMs(): Long
    fun postDelayed(task: Runnable, delayMs: Long)
    fun removeCallbacks(task: Runnable)
}

/** Serialized by the map owner. A recovered journal grants observation, never launch authority. */
class NavigationMapLifecycle(
    private val session: NavigationRouteSession,
    private val operations: MapOperationSink,
    private val main: MapTimer,
    private val journal: MapStartStore?,
    private val edits: NavigationEditCoordinator,
    private val adapter: () -> NavigationMapPort?,
    private val completeSdkPlan: (String, List<MapRoute>?) -> Unit,
    private val message: () -> String?,
    private val showMap: (Boolean) -> Unit,
    private val publish: (String?, Boolean) -> Unit,
) {
    @Volatile var pending: PendingMapStart? = null
        private set
    var lastStart: NavigationActionResult? = null
    @Volatile var recoveryBlocked = false

    private fun update(message: String? = null, keepMessage: Boolean = false) = publish(message, keepMessage)
    private fun invalidatePreview() = edits.invalidatePreview()

    fun restore() {
        try {
            val saved = journal?.read() ?: return
            operations.claimLaunch(saved.operationId)
            pending = saved
            session.restoreStart(saved.start)
            lastStart = NavigationActionResult(saved.operationId, NavigationActionStatus.UNKNOWN, UNKNOWN_START)
            update(UNKNOWN_START)
            reconcile()
        } catch (_: Exception) {
            recoveryBlocked = true
            update(UNKNOWN_START)
        }
    }

    private var reserving = false

    /** Ignore reentrant receipts throughout persistence and SDK preparation. A provider may
     * synchronously acknowledge only after claiming the final permission to cross its boundary. */
    fun reserve(
        operationId: String, id: String, planId: String, pathId: String, stillValid: () -> Boolean,
        submit: (MapStart, () -> Boolean) -> Unit,
    ): Boolean {
        val request = if (reserving || pending != null || recoveryBlocked) null
            else session.reserveStart(id, planId, pathId)
        if (request == null) {
            operations.finish(id, REJECTED)
            return false
        }
        reserving = true
        val record = PendingMapStart(operationId, request)
        var claimed = false
        var available = false
        fun valid() = runCatching(stillValid).getOrDefault(false) && !recoveryBlocked &&
            pending === record && session.snapshot.starting === request
        try {
            if (save(record) && valid()) {
                available = true
                submit(request) {
                    if (!available) false else {
                        available = false
                        claimed = valid()
                        reserving = !claimed
                        claimed
                    }
                }
            }
            return claimed
        } finally {
            available = false
            if (!claimed) {
                session.startFailed(request)
                if (pending === record) save(null)
                operations.finish(id, REJECTED)
                if (recoveryBlocked) update(UNKNOWN_START)
            }
            reserving = false
        }
    }

    private fun save(next: PendingMapStart?): Boolean {
        if (!runCatching { journal?.write(next) ?: true }.getOrDefault(false)) {
            recoveryBlocked = true
            update(UNKNOWN_START)
            return false
        }
        pending = next
        return true
    }

    fun markUnknown(request: MapStart) {
        if (reserving) return
        val record = pending?.takeIf { it.start == request && session.snapshot.starting == request } ?: return
        operations.finish(request.tripId, UNKNOWN)
        lastStart = NavigationActionResult(record.operationId, NavigationActionStatus.UNKNOWN, UNKNOWN_START)
        update(UNKNOWN_START)
        reconcile()
    }

    fun reconcile() {
        if (reserving) return
        val record = pending ?: return
        val adapter = adapter() ?: return
        val result = runCatching { adapter.reconcile(record.start) }.getOrDefault(MapObservation.Unknown)
        if (pending != record) return
        when (result) {
            MapObservation.Unknown -> Unit
            MapObservation.NotStarted -> {
                val active = session.snapshot.active
                if (active != null) onMapEvent(NavigationMapEvent.Arrived(active.identity))
                else onMapEvent(NavigationMapEvent.StartFailed(record.start))
            }
            is MapObservation.Active -> confirmStart(record.start, result.identity, result.recovered, result.outstanding)
        }
    }

    private fun confirmStart(
        request: MapStart, identity: MapTripIdentity, recovered: MapActiveTrip? = null, outstanding: MapEdit? = null,
    ) {
        val record = pending?.takeIf { it.start == request } ?: return
        if (record.stopTarget != null && record.stopTarget != identity) return
        if (outstanding != null && outstanding.previous.tripId != identity.tripId) return
        if (!session.started(request, identity, recovered)) return
        // Restore the receipt guard only. Never restore a preview, action or failure callback.
        edits.restore(outstanding)
        operations.finish(request.tripId, SUCCEEDED)
        lastStart = NavigationActionResult(record.operationId, NavigationActionStatus.STARTED, "已确认导航开始")
        showMap(true)
        if (record.stopId == null) update(if (outstanding != null) UNKNOWN_EDIT else lastStart?.message)
        else if (record.stopTarget == null) sendStop(record)
        else {
            session.reserveStop(requireNotNull(record.stopId))
            update("已发送结束请求，请在地图中确认")
        }
    }

    fun stop(): String {
        if (reserving) return "正在确认导航状态"
        val record = pending ?: return "当前没有可确认的导航"
        if (record.stopTarget != null) {
            reconcile()
            return "已发送结束请求，请在地图中确认"
        }
        val requested = if (record.stopId != null) record else record.copy(stopId = operations.begin(STOP))
        if (!save(requested)) return UNKNOWN_START
        if (session.snapshot.active != null) return sendStop(requested)
        update("正在确认导航状态")
        reconcile()
        return message() ?: "正在确认导航状态"
    }

    private fun sendStop(record: PendingMapStart): String {
        val stopId = requireNotNull(record.stopId)
        val adapter = adapter() ?: return UNKNOWN_START
        val identity = session.reserveStop(stopId) ?: return "正在确认导航状态"
        session.snapshot.search?.let {
            session.cancelSearch(it)
            operations.finish(it.operationId, CANCELLED)
        }
        // Persist the claim before crossing the port, even if the process dies during stop().
        if (!save(record.copy(stopTarget = identity))) return UNKNOWN_START
        invalidatePreview()
        val accepted = runCatching { adapter.stop(stopId, identity) }.getOrNull()
        if (accepted == true) edits.restore(null)
        operations.finish(stopId, when (accepted) {
            true -> ACCEPTED
            false -> FAILED
            null -> UNKNOWN
        })
        val message = if (accepted == true) "已发送结束请求，请在地图中确认" else "结束请求未确认，请在地图中手动结束"
        if (session.snapshot.active?.identity == identity) {
            update(message)
            reconcile()
        }
        return message
    }

    fun failPlan(id: String) {
        if (session.planFailed(id)) completeSdkPlan(id, null)
    }

    fun failSearch(id: String, identity: MapTripIdentity, outcome: MapOutcome) {
        val search = session.snapshot.search
        if (search?.pending(id, identity) != true) return
        session.cancelSearch(search)
        operations.finish(id, outcome)
        update("暂未取得沿途地点")
    }

    fun onMapEvent(event: NavigationMapEvent) {
        if (reserving && (event is NavigationMapEvent.Started || event is NavigationMapEvent.StartFailed)) return
        when (event) {
            is NavigationMapEvent.Routes -> {
                if (session.routes(event.operationId, event.values)) {
                    completeSdkPlan(event.operationId, session.snapshot.plan?.routes)
                } else failPlan(event.operationId)
            }
            is NavigationMapEvent.PlanFailed -> failPlan(event.operationId)
            is NavigationMapEvent.Started -> {
                val request = event.request
                confirmStart(request, MapTripIdentity(request.tripId, 1, request.pathId))
            }
            is NavigationMapEvent.StartFailed -> if (session.startFailed(event.request)) {
                operations.finish(event.request.tripId, FAILED)
                val record = requireNotNull(pending)
                operations.finish(record.stopId, CANCELLED)
                val cleared = save(null)
                lastStart = if (cleared) NavigationActionResult(record.operationId, NavigationActionStatus.FAILED, "未启动导航")
                    else NavigationActionResult(record.operationId, NavigationActionStatus.UNKNOWN, UNKNOWN_START)
                update(lastStart?.message)
            }
            is NavigationMapEvent.Progress -> {
                // A detached provider can first expose its verified path on a live guidance frame.
                if (session.snapshot.starting?.tripId == event.value.identity.tripId && session.snapshot.plan == null)
                    reconcile()
                if (session.progress(event.value)) {
                    update(keepMessage = !event.value.remainingVerified || message() != CHECKING_ROUTE)
                    if (!event.value.remainingVerified) invalidatePreview()
                    main.removeCallbacks(expireProgress)
                    main.postDelayed(expireProgress, event.value.expiryDelay(main.elapsedMs()))
                }
            }
            is NavigationMapEvent.RouteUnverified -> {
                val search = session.snapshot.search
                if (session.invalidateProgress(event.identity)) {
                    operations.finish(search?.operationId, CANCELLED)
                    update(if (edits.pending) UNKNOWN_EDIT else CHECKING_ROUTE)
                    invalidatePreview()
                }
            }
            is NavigationMapEvent.WaypointsPassed -> {
                val search = session.snapshot.search
                if (session.passed(event.previous, event.count)) {
                    operations.finish(search?.operationId, CANCELLED)
                    update(if (edits.pending) UNKNOWN_EDIT else "已更新剩余途经点")
                    invalidatePreview()
                }
            }
            is NavigationMapEvent.EditApplied -> edits.applied(event) { operations.finish(it, CANCELLED) }
            is NavigationMapEvent.EditFailed -> edits.failed(event)
            is NavigationMapEvent.RouteChanged -> {
                val search = session.snapshot.search
                if (session.changeRoute(event.previous, event.pathId)) {
                    operations.finish(search?.operationId, CANCELLED)
                    update(if (!edits.pending) "高德已更新当前路线" else UNKNOWN_EDIT)
                    invalidatePreview()
                }
            }
            is NavigationMapEvent.Arrived -> {
                val search = session.snapshot.search
                if (session.arrived(event.identity)) {
                    operations.finish(search?.operationId, CANCELLED)
                    showMap(false)
                    save(null)
                    edits.restore(null)
                    update("已确认行程结束")
                    invalidatePreview()
                }
            }
            is NavigationMapEvent.SearchResults -> {
                val values = event.values
                if (values == null) {
                    failSearch(event.operationId, event.identity, FAILED)
                } else if (session.searchResults(event.operationId, event.identity, values)) {
                    val candidates = requireNotNull(session.snapshot.search)
                    main.postDelayed({
                        if (session.expireSearch(candidates)) update(keepMessage = true)
                    }, candidates.expiryDelay(main.elapsedMs()))
                    operations.finish(event.operationId, if (values.isEmpty()) NO_RESULTS else SUCCEEDED)
                    update(if (values.isEmpty()) "这段剩余路线没有返回符合类别的地点" else null)
                } else failSearch(event.operationId, event.identity, TIMEOUT)
            }
        }
    }

    private val expireProgress = Runnable { update(keepMessage = true) }

    companion object {
        const val UNKNOWN_START = "导航状态未知，请到地图确认，暂不能再次启动"
        private const val CHECKING_ROUTE = "正在核对剩余路线"
    }
}
