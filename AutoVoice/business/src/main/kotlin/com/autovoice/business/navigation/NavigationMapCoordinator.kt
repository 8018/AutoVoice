package com.autovoice.business.navigation

import com.autovoice.business.navigation.NavigationMapLifecycle.Companion.UNKNOWN_START
import com.autovoice.business.navigation.MapOperation.*
import com.autovoice.business.navigation.MapOutcome.*

interface ExternalMapAssistance {
    val enabled: Boolean
    fun requestStart(stops: List<String>, restore: ExternalRouteRestore?, valid: () -> Boolean): Boolean
    fun requestStop(currentTarget: () -> Boolean): String
}

/** All provider-independent navigation state and decisions live on the map owner's lane. */
abstract class NavigationMapCoordinator<T : NavigationMapPort>(
    private val main: NavigationDispatcher,
    private val hasLocation: () -> Boolean,
    private val createMap: ((NavigationMapEvent) -> Unit) -> T?,
    private val configured: Boolean,
    private val position: () -> NavigationTarget?,
    private val refreshPosition: () -> Unit,
    private val publish: (NavigationMapState) -> Unit,
    captureOperationRecorder: () -> ((NavigationOperationSample) -> Unit)?,
    private val journal: MapStartStore? = null,
    private val assistance: ExternalMapAssistance,
    private val formatEta: (MapProgress?, Long) -> String,
    private val convert: (T, NavigationTarget) -> NavigationTarget?,
    private val detach: (T, MapActiveTrip?) -> Unit,
) : AutoCloseable {
    val elapsedMs: () -> Long = main::elapsedMs
    private val session = NavigationRouteSession(elapsedMs)
    val operations = NavigationOperationTracker(main::elapsedMs, captureOperationRecorder)
    protected var sdk: T? = null
        private set
    @Volatile private var sdkEnabled = false
    @Volatile private var closed = false
    private var mapVisible = false
    private var guidanceVolumePercent = 100
    @Volatile private var latest = NavigationMapState(sdkConfigured = configured)
    private val lifecycle: NavigationMapLifecycle by lazy {
        NavigationMapLifecycle(session, operations, main, journal, edits, { sdk }, ::completeSdkPlan,
            { latest.message }, { mapVisible = it }, ::update)
    }
    private val externalHandoff = ExternalNavigationHandoff(
        main = main,
        assistance = assistance,
        operations = operations,
        isBlocked = { closed || sdkEnabled || lifecycle.recoveryBlocked || lifecycle.pending != null ||
            session.snapshot.active != null || session.snapshot.starting != null },
        onStateChanged = { msg, keep -> update(msg, keep) },
        onRecoveryBlocked = { lifecycle.recoveryBlocked = true },
        memoryMs = NavigationTiming.EXTERNAL_MEMORY_MS,
        unknownStartMessage = UNKNOWN_START,
    )
    private var sdkPlan: Pair<String, (List<MapRoute>?) -> Unit>? = null
    val embeddedAvailable: Boolean get() = sdkEnabled && !closed

    private var launching = false

    fun enableUnifiedNavigation(opener: (String) -> PreparedNavigationUri) {
        if (closed || externalHandoff.uriOpener != null) return
        launching = true
        try {
            externalHandoff.uriOpener = opener
            lifecycle.restore()
        } finally {
            launching = false
        }
    }

    fun convertGps(point: NavigationTarget): NavigationTarget? {
        if (!embeddedAvailable || !main.isMainThread() || point.coordinateSystem != NavigationCoordinateSystem.WGS84) return null
        return runCatching { sdk?.let { convert(it, point) } }.getOrNull()?.takeIf {
            it.name == point.name && it.coordinateSystem == NavigationCoordinateSystem.GCJ02
        }
    }

    fun enableEmbedded() {
        if (closed || sdkEnabled || !configured) return
        val adapter = createMap(::onMapEvent)
        sdk = adapter
        sdkEnabled = adapter != null
        if (sdkEnabled) clearExternal()
        guidanceVolumePercent = 100
        update(if (sdkEnabled) "已启用高德内嵌导航" else "高德内嵌导航初始化失败，仍可使用高德地图")
        reconcile()
    }

    /** Only the bound SDK receives this request. The owner decides what to do with its routes. */
    fun planTrip(request: MapPlanRequest, complete: (List<MapRoute>?) -> Unit) {
        onMain(onClosed = { complete(null) }) {
            val adapter = sdk
            val origin = request.origin ?: position()
            if (externalHandoff.uriOpener == null || adapter == null || lifecycle.recoveryBlocked || lifecycle.pending != null || !hasLocation() ||
                origin == null || request.id.isBlank() || request.destinationIsGps ||
                !session.beginPlan(request.copy(origin = origin))) {
                if (origin == null) refreshPosition()
                complete(null)
                return@onMain
            }
            val previous = sdkPlan
            sdkPlan = request.id to complete
            if (latest.routeSummaries.isNotEmpty()) update(keepMessage = true)
            previous?.second?.invoke(null)
            if (sdkPlan?.first != request.id) return@onMain
            val plan = requireNotNull(session.snapshot.plan).request
            if (!runCatching { adapter.plan(plan) }.getOrDefault(false)) lifecycle.failPlan(request.id)
            else main.postDelayed({ lifecycle.failPlan(request.id) }, NavigationTiming.PLAN_TIMEOUT_MS)
        }
    }

    private fun completeSdkPlan(id: String, routes: List<MapRoute>?) {
        val callback = sdkPlan?.takeIf { it.first == id }?.second ?: return
        sdkPlan = null
        if (routes != null) update(keepMessage = true)
        callback(routes)
    }

    /** A path ID can recur in later plans. Never look up an estimate by ordinal or path alone. */
    fun routeSummary(planId: String, pathId: String): String? {
        if (closed || !main.isMainThread()) return null
        return latest.routeSummaries[planId to pathId]
    }

    private fun launchSdk(adapter: NavigationMapPort, request: MapStart, authorize: MapAuthorization) {
        val accepted = try {
            adapter.start(request, authorize)
        } catch (_: Exception) {
            lifecycle.markUnknown(request)
            return
        }
        if (session.snapshot.starting != request) return // A synchronous receipt wins.
        if (!accepted) {
            onMapEvent(NavigationMapEvent.StartFailed(request))
            return
        }
        update("等待高德确认开始导航")
        main.postDelayed({
            if (session.snapshot.starting == request) {
                operations.finish(request.tripId, TIMEOUT)
                lifecycle.markUnknown(request)
            }
        }, NavigationTiming.PLAN_TIMEOUT_MS)
    }

    /** Invoked by NavigationEffects. SDK, URI and recovery share the same serialized map lane. */
    fun dispatchStart(
        operationId: String,
        trip: NavigationTrip,
        planId: String?,
        pathId: String?,
        stillValid: () -> Boolean,
    ): NavigationActionResult {
        if (closed || externalHandoff.uriOpener == null || !operations.claimLaunch(operationId)) return rejected(operationId)
        val requested = trip.copy(waypoints = trip.waypoints.toList())
        val waiting = NavigationActionResult(operationId, NavigationActionStatus.PENDING, "正在确认启动请求")
        fun executeAuthorized(authorization: String): NavigationActionResult {
            if (lifecycle.pending != null || lifecycle.recoveryBlocked || session.snapshot.starting != null ||
                session.snapshot.active != null) return rejected(operationId, "请先确认当前导航状态")
            val plan = session.snapshot.plan
            if (!runCatching(stillValid).getOrDefault(false)) return rejected(operationId)
            val adapter = sdk
            if (planId == null && pathId == null && adapter == null) {
                return handoff(operationId, requested, authorization, stillValid)
            }
            if (adapter == null || planId == null || pathId == null || !runCatching(hasLocation).getOrDefault(false) ||
                session.snapshot.plan !== plan || plan?.request?.trip != requested) return rejected(operationId)
            val id = operations.begin(START)
            var submittedAt = 0L
            fun valid(): Boolean {
                if (!hasLocation()) return false
                submittedAt = main.elapsedMs()
                return stillValid() && !closed && sdkEnabled && sdk === adapter &&
                    session.snapshot.plan === plan && plan.request.trip == requested &&
                    session.snapshot.active == null && !externalHandoff.handingOff
            }
            val claimed = lifecycle.reserve(operationId, id, planId, pathId, ::valid) { request, authorize ->
                var report: (() -> Unit)? = null
                try {
                    launchSdk(adapter, request) {
                        if (!authorize()) false else {
                            lifecycle.lastStart = waiting
                            report = operations.submitted(id, authorization, submittedAt)
                            true
                        }
                    }
                } finally {
                    report?.invoke()
                }
            }
            if (!claimed) return rejected(operationId, if (lifecycle.recoveryBlocked) UNKNOWN_START else "行程已变更，请重新确认")
            return lifecycle.lastStart ?: waiting
        }
        fun execute(): NavigationActionResult {
            if (launching || externalHandoff.handingOff || closed) return rejected(operationId)
            launching = true
            try {
                val authorization = operations.begin(TRIP_AUTHORIZATION)
                try {
                    return executeAuthorized(authorization)
                } finally {
                    operations.finish(authorization, REJECTED)
                }
            } finally {
                launching = false
            }
        }
        if (main.isMainThread()) return execute()
        onMain {
            val result = execute()
            if (!result.accepted && result.userFeedback != null) update(result.message)
        }
        return waiting
    }

    private fun rejected(id: String, reason: String = "行程已变更，请重新确认") =
        NavigationActionResult(id, NavigationActionStatus.FAILED, reason, NavigationActionError.INVALID_REQUEST)

    private fun handoff(
        operationId: String, trip: NavigationTrip, authorization: String,
        stillValid: () -> Boolean, previous: ExternalRoute? = null,
    ): NavigationActionResult {
        if (!NavigationHandoff.canHandoff(trip)) return rejected(operationId, "外部地图无法使用这些途经点，请重新选择")
        val result = externalHandoff.handoff(
            operationId, trip, NavigationHandoff.handoffUri(trip), authorization, stillValid, previous, ::rejected,
        )
        if (result.status != NavigationActionStatus.FAILED || result.error == NavigationActionError.MAP_OPEN_FAILED) {
            lifecycle.lastStart = result
            update(result.message)
        }
        return result
    }

    private fun externalRoute(): ExternalRoute? = externalHandoff.route()

    fun externalTripKey(): String? = externalHandoff.tripKey()

    private fun clearExternal() { externalHandoff.clear() }

    fun forgetExternal(expected: String): String = externalHandoff.forget(expected)

    fun reconcile() = lifecycle.reconcile()

    /** A pending start and its first confirmed route share one stop subject. */
    fun activeTrip(): String? = latest.snapshot.tripKey()

    private val edits = NavigationEditCoordinator(
        session, object : EditScheduler {
            override fun elapsedMs() = main.elapsedMs()
            override fun isMainThread() = main.isMainThread()
            override fun postDelayed(task: Runnable, delayMs: Long) = main.postDelayed(task, delayMs)
            override fun dispatch(onClosed: () -> Unit, action: () -> Unit) = onMain(onClosed, action)
        },
        { sdk }, position, hasLocation, ::activeTrip, ::verifiedTrip, ::externalRoute,
        { externalHandoff.handingOff }, { trip, previous, valid ->
            val authorization = operations.begin(TRIP_AUTHORIZATION)
            try { handoff(authorization, trip, authorization, valid, previous) }
            finally { operations.finish(authorization, REJECTED) }
        }, { update(it) }, { latest.message }, ::formatNavigationDuration, ::formatNavigationDistance,
    ).also { externalHandoff.invalidatePreview = it::invalidatePreview }

    private fun verifiedTrip(): NavigationTrip? {
        val state = latest
        if (!embeddedAvailable || lifecycle.recoveryBlocked || state.snapshot.stopping != null ||
            state.liveProgress(main.elapsedMs())?.remainingVerified != true) return null
        return state.snapshot.active?.trip
    }

    fun editableTrip() = edits.editableTrip()
    private fun invalidatePreview() = edits.invalidatePreview()
    fun previewEdit(expected: String, trip: NavigationTrip, done: (String?) -> Unit) =
        edits.previewEdit(expected, trip, done)
    fun editVerification(expected: String, trip: NavigationTrip, ticket: InTripEditing.Ticket) =
        edits.editVerification(expected, trip, ticket)
    fun commitEdit(expected: String, trip: NavigationTrip, onFailure: () -> Unit = {}) =
        edits.commitEdit(expected, trip, onFailure)
    fun prepareEditVerification(expected: String, trip: NavigationTrip, evidence: List<EditEvidence>,
                           identity: com.autovoice.business.api.TaskKey, ticket: InTripEditing.Ticket, port: EditEvidencePort) =
        edits.prepareVerification(expected, trip, evidence, identity, ticket, port)

    fun stopTrip(expected: String): String {
        if (closed || externalHandoff.uriOpener == null || activeTrip() != expected) return "导航行程已变更"
        if (!main.isMainThread()) {
            onMain { stopTrip(expected) }
            return "正在确认导航状态"
        }
        return lifecycle.stop()
    }

    fun requestStop(rendered: NavigationRouteSnapshot): String =
        rendered.tripKey()?.let(::stopTrip) ?: "请在地图内确认并结束导航"

    fun report(message: String) { update(message) }

    fun currentSearch(): MapSearch? = if (closed) null else latest.snapshot.currentSearch(main.elapsedMs())

    fun search(category: MapAlongCategory): String {
        val id = operations.begin(SEARCH)
        val adapter = sdk ?: return finish(id, UNSUPPORTED, "当前无法搜索高德路线沿途地点")
        val previous = session.snapshot.search
        val identity = session.beginSearch(id) ?: return finish(id, REJECTED, "当前没有可查询的活动路线")
        operations.finish(previous?.operationId, CANCELLED)
        val accepted = runCatching { adapter.search(id, identity, category) }.getOrDefault(false)
        // A synchronous result (or cancellation) takes precedence over the SDK return value.
        val search = session.snapshot.search
        if (search?.operationId != id) return latest.message ?: "沿途搜索已结束"
        if (search.results != null) return latest.message ?: "已取得沿途地点"
        if (!accepted) {
            session.cancelSearch()
            update("暂时无法读取剩余路线")
            return finish(id, FAILED, "暂时无法读取剩余路线")
        }
        update("正在搜索沿途${category.label}")
        main.postDelayed({
            lifecycle.failSearch(id, identity, TIMEOUT)
        }, search.expiryDelay(main.elapsedMs()))
        return "正在搜索沿途${category.label}"
    }

    fun cancelSearch(): String {
        val id = operations.begin(CANCEL_SEARCH)
        val search = session.snapshot.search
        if (!session.cancelSearch()) return finish(id, REJECTED, "当前没有沿途搜索")
        operations.finish(search?.operationId, CANCELLED)
        update()
        return finish(id, SUCCEEDED, "已放弃沿途搜索")
    }

    fun setMapVisible(visible: Boolean) {
        val id = operations.begin(MAP_VISIBILITY)
        if (visible && session.snapshot.active == null) return operations.finish(id, REJECTED)
        mapVisible = visible
        update()
        operations.finish(id, SUCCEEDED)
    }

    fun mapAction(action: MapViewAction): String = executeMapAction(sdk, action, operations)

    fun mute(muted: Boolean): String = executeGuidanceMute(sdk, muted, operations)

    fun volume(percent: Int): String = executeGuidanceVolume(sdk, percent, operations) { guidanceVolumePercent = it }

    private fun finish(id: String, outcome: MapOutcome, message: String): String {
        operations.finish(id, outcome)
        return message
    }

    fun stopExternalFromVoice(): String {
        if (closed || lifecycle.recoveryBlocked || lifecycle.pending != null || activeTrip() != null) return "请在地图内确认并结束导航"
        val token = externalHandoff.handoffToken
        val expected = externalTripKey()
        val result = assistance.requestStop {
            !closed && !lifecycle.recoveryBlocked && lifecycle.pending == null && activeTrip() == null &&
                externalHandoff.handoffToken === token
        }
        if (expected != null && assistance.enabled) onMain {
            if (externalHandoff.external?.key == expected) {
                clearExternal()
                update(result)
            }
        }
        return result
    }

    private fun recordUnavailable(operation: MapOperation, outcome: MapOutcome, message: String): String =
        finish(operations.begin(operation), outcome, message)

    /** Voice input can arrive off-main. Read-only answers use a coherent immutable snapshot. */
    fun mapCommand(expectedTrip: String?, text: String): String? = dispatchNavigationVoiceCommand(
        expectedTrip = expectedTrip,
        text = text,
        closed = closed,
        state = latest,
        elapsedMs = main::elapsedMs,
        formatNavigationEta = formatEta,
        currentGuidanceVolume = { guidanceVolumePercent },
        recordUnavailable = ::recordUnavailable,
        control = ::control,
        enqueue = ::enqueue,
        isActiveSearch = { activeSearch ->
            session.snapshot.currentSearch(main.elapsedMs()) === activeSearch
        },
        requestStop = ::requestStop,
        cancelSearch = ::cancelSearch,
        search = ::search,
        mute = ::mute,
        volume = ::volume,
        mapAction = ::mapAction,
    )

    private fun control(
        state: NavigationMapState,
        operation: MapOperation,
        unavailable: String,
        action: () -> String,
    ): String {
        val identity = state.snapshot.active?.identity
        if (!state.embeddedEnabled) return recordUnavailable(operation, UNSUPPORTED, unavailable)
        if (identity == null || !acceptsNavigationControl(state.snapshot, identity)) {
            return recordUnavailable(operation, REJECTED, unavailable)
        }
        return enqueue(operation, { acceptsNavigationControl(session.snapshot, identity) }, action)
    }

    private fun enqueue(operation: MapOperation, isCurrent: () -> Boolean, action: () -> String): String {
        fun execute(): String {
            if (!isCurrent()) return recordUnavailable(operation, REJECTED, "")
            return action().also { update(it) }
        }
        if (main.isMainThread()) {
            return if (closed) recordUnavailable(operation, UNKNOWN, "") else execute()
        }
        onMain(onClosed = { recordUnavailable(operation, UNKNOWN, "") }) { execute() }
        return "正在处理导航操作，请查看结果"
    }

    private fun onMapEvent(event: NavigationMapEvent) = onMain { lifecycle.onMapEvent(event) }

    private fun update(message: String? = null, keepMessage: Boolean = false) {
        if (closed) return
        val outside = externalRoute()
        val state = NavigationMapState(
            externalKey = outside?.key,
            externalTrip = outside?.trip?.let { it.copy(waypoints = it.waypoints.toList()) },
            sdkConfigured = configured, embeddedEnabled = sdkEnabled,
            snapshot = session.snapshot.copy(plan = null),
            routeSummaries = session.snapshot.plan?.let { plan ->
                plan.routes?.associate { (plan.request.id to it.id) to formatRouteSummary(it) }
            }.orEmpty(),
            lastStart = lifecycle.lastStart,
            message = if (keepMessage) latest.message else message, showMap = mapVisible,
            freshProgress = session.freshProgress(),
        )
        latest = state
        publish(state)
    }

    private fun onMain(onClosed: () -> Unit = {}, action: () -> Unit) {
        val run = Runnable { if (closed) onClosed() else action() }
        if (main.isMainThread()) run.run()
        else main.post(run)
    }

    override fun close() {
        closed = true
        clearExternal()
        sdkPlan?.first?.let { completeSdkPlan(it, null) }
        invalidatePreview()
        edits.restore(null)
        operations.finishPending(UNKNOWN)
        main.clear()
        val active = session.snapshot.active
        session.close()
        runCatching {
            if (lifecycle.pending != null) sdk?.let { detach(it, active) } else sdk?.close()
        }
        sdk = null
        sdkEnabled = false
    }

}
