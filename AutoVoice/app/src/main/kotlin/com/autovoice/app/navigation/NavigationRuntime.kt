package com.autovoice.app.navigation

import com.autovoice.navigation.TripEditPolicy
import android.content.Context
import android.content.pm.PackageManager
import android.view.View
import com.autovoice.app.navigation.NavigationOperation.*
import com.autovoice.app.navigation.NavigationOutcome.*
import com.autovoice.voicebusiness.navigation.*

internal class NavigationRuntime(
    private val main: NavigationDispatcher,
    private val hasLocation: () -> Boolean,
    private val createMap: ((NavigationMapEvent) -> Unit) -> AndroidNavigationMap?,
    private val key: String,
    private val position: () -> NavigationTarget?,
    private val refreshPosition: () -> Unit,
    private val publish: (NavigationRuntimeUi) -> Unit,
    captureOperationRecorder: () -> ((NavigationOperationSample) -> Unit)?,
    private val journal: MapStartJournal? = null,
) : AutoCloseable {
    constructor(
        context: Context,
        key: String,
        position: () -> NavigationTarget?,
        refreshPosition: () -> Unit,
        publish: (NavigationRuntimeUi) -> Unit,
        captureOperationRecorder: () -> ((NavigationOperationSample) -> Unit)?,
    ) : this(
        AndroidNavigationDispatcher(),
        { context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED },
        { listener -> createAmapNavigation(context, key, listener) },
        key, position, refreshPosition, publish, captureOperationRecorder, AndroidMapStartJournal(context),
    )

    private val session = NavigationRouteSession(main::elapsedMs)
    internal val operations = NavigationOperationTracker(main::elapsedMs, captureOperationRecorder)
    private var sdk: AndroidNavigationMap? = null
    @Volatile private var sdkEnabled = false
    @Volatile private var closed = false
    private var mapVisible = false
    private var guidanceVolumePercent = 100
    @Volatile private var latest = NavigationRuntimeUi(sdkConfigured = key.isNotBlank())
    @Volatile private var pending: PendingMapStart? = null
    private var lastStart: NavigationActionResult? = null
    @Volatile private var recoveryBlocked = false
    private val externalHandoff = ExternalNavigationHandoff(
        main = main,
        operations = operations,
        isBlocked = { closed || sdkEnabled || recoveryBlocked || pending != null },
        onStateChanged = { msg, keep -> update(msg, keep) },
        onRecoveryBlocked = { recoveryBlocked = true },
        memoryMs = EXTERNAL_MEMORY_MS,
        unknownStartMessage = UNKNOWN_START,
    )
    private var sdkPlan: Pair<String, (List<MapRoute>?) -> Unit>? = null
    val embeddedAvailable: Boolean get() = sdkEnabled && !closed

    fun enableUnifiedNavigation(opener: (String) -> Boolean) {
        if (closed || externalHandoff.uriOpener != null) return
        externalHandoff.uriOpener = opener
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

    fun convertGps(point: NavigationTarget): NavigationTarget? {
        if (!embeddedAvailable || !main.isMainThread() || point.coordinateSystem != NavigationCoordinateSystem.WGS84) return null
        return runCatching { sdk?.convertGps(point) }.getOrNull()?.takeIf {
            it.name == point.name && it.coordinateSystem == NavigationCoordinateSystem.GCJ02
        }
    }

    fun enableEmbedded() {
        if (closed || sdkEnabled || key.isBlank()) return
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
            if (externalHandoff.uriOpener == null || adapter == null || recoveryBlocked || pending != null || !hasLocation() ||
                origin == null || request.id.isBlank() || request.destinationIsGps ||
                !session.beginPlan(request.copy(origin = origin))) {
                if (origin == null) refreshPosition()
                complete(null)
                return@onMain
            }
            val previous = sdkPlan
            sdkPlan = request.id to complete
            previous?.second?.invoke(null)
            if (sdkPlan?.first != request.id) return@onMain
            val plan = requireNotNull(session.snapshot.plan).request
            if (!runCatching { adapter.plan(plan) }.getOrDefault(false)) failPlan(request.id)
            else main.postDelayed({ failPlan(request.id) }, PLAN_TIMEOUT_MS)
        }
    }

    private fun completeSdkPlan(id: String, routes: List<MapRoute>?) {
        val callback = sdkPlan?.takeIf { it.first == id }?.second ?: return
        sdkPlan = null
        callback(routes)
    }

    /** A path ID can recur in later plans. Never look up an estimate by ordinal or path alone. */
    fun routeSummary(planId: String, pathId: String): String? {
        if (closed || !main.isMainThread()) return null
        val plan = session.snapshot.plan?.takeIf { it.request.id == planId } ?: return null
        val route = plan.routes?.singleOrNull { it.id == pathId } ?: return null
        return formatRouteSummary(route)
    }

    private fun launchSdk(adapter: AndroidNavigationMap, request: MapStart) {
        val accepted = try {
            adapter.start(request)
        } catch (_: Exception) {
            operations.finish(request.tripId, UNKNOWN)
            markUnknown(request)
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
                markUnknown(request)
            }
        }, PLAN_TIMEOUT_MS)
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
            if (pending != null || recoveryBlocked || session.snapshot.starting != null ||
                session.snapshot.active != null) return rejected(operationId, "请先确认当前导航状态")
            if (!runCatching(stillValid).getOrDefault(false)) return rejected(operationId)
            val adapter = sdk
            if (planId == null && pathId == null && adapter == null) {
                return handoff(operationId, requested, authorization)
            }
            if (adapter == null || planId == null || pathId == null || !hasLocation() ||
                session.snapshot.plan?.request?.trip != requested) return rejected(operationId)
            val id = operations.begin(START)
            val request = session.reserveStart(id, planId, pathId)
            if (request == null || !save(PendingMapStart(operationId, request))) {
                if (request != null) session.startFailed(request)
                operations.finish(id, REJECTED)
                return rejected(operationId)
            }
            lastStart = waiting
            operations.finish(authorization, SUCCEEDED)
            operations.submitted(id)
            launchSdk(adapter, request)
            return lastStart ?: waiting
        }
        fun execute(): NavigationActionResult {
            val authorization = operations.begin(TRIP_AUTHORIZATION)
            try {
                return executeAuthorized(authorization)
            } finally {
                // A submission consumes this observation first. A refused launch never enters the SDK/URI cohort.
                operations.finish(authorization, REJECTED)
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
        operationId: String, trip: NavigationTrip, authorization: String, previous: ExternalRoute? = null,
    ): NavigationActionResult {
        if (!NavigationHandoff.canHandoff(trip)) return rejected(operationId, "外部地图无法使用这些途经点，请重新选择")
        val result = externalHandoff.handoff(
            operationId, trip, NavigationHandoff.handoffUri(trip), authorization, previous, ::rejected,
        )
        if (result.status != NavigationActionStatus.FAILED || result.error == NavigationActionError.MAP_OPEN_FAILED) {
            lastStart = result
            update(result.message)
        }
        return result
    }

    private fun externalRoute(): ExternalRoute? = externalHandoff.route()

    fun externalTripKey(): String? = externalHandoff.tripKey()

    private fun clearExternal() { externalHandoff.clear() }

    fun forgetExternal(expected: String): String = externalHandoff.forget(expected)

    private fun save(next: PendingMapStart?): Boolean {
        if (!runCatching { journal?.write(next) ?: true }.getOrDefault(false)) {
            recoveryBlocked = true
            update(UNKNOWN_START)
            return false
        }
        pending = next
        return true
    }

    private fun markUnknown(request: MapStart) {
        val record = pending?.takeIf { it.start == request && session.snapshot.starting == request } ?: return
        lastStart = NavigationActionResult(record.operationId, NavigationActionStatus.UNKNOWN, UNKNOWN_START)
        update(UNKNOWN_START)
        reconcile()
    }

    fun reconcile() {
        val record = pending ?: return
        val adapter = sdk ?: return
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
        submitting = outstanding?.let { Submission(it) {} }
        operations.finish(request.tripId, SUCCEEDED)
        lastStart = NavigationActionResult(record.operationId, NavigationActionStatus.STARTED, "已确认导航开始")
        mapVisible = true
        if (record.stopId == null) update(if (outstanding != null) UNKNOWN_EDIT else lastStart?.message)
        else if (record.stopTarget == null) sendStop(record)
        else {
            session.reserveStop(requireNotNull(record.stopId))
            update("已发送结束请求，请在地图中确认")
        }
    }

    /** A pending start and its first confirmed route share one stop subject. */
    fun activeTrip(): String? = latest.snapshot.tripKey()

    private data class Preview(val edit: MapEdit, val done: (String?) -> Unit)
    private data class ConfirmedPreview(val edit: MapEdit, val confirmedAtMs: Long)
    private var preview: Preview? = null
    private var confirmedPreview: ConfirmedPreview? = null
    private class Submission(val edit: MapEdit, val onFailure: () -> Unit)
    @Volatile private var submitting: Submission? = null

    fun editableTrip(): NavigationTrip? {
        externalRoute()?.trip?.let { return it.copy(waypoints = it.waypoints.toList()) }
        val state = latest
        if (!embeddedAvailable || recoveryBlocked || submitting != null || state.snapshot.stopping != null ||
            state.liveProgress(main.elapsedMs())?.remainingVerified != true) return null
        return state.snapshot.active?.trip?.let { it.copy(waypoints = it.waypoints.toList()) }
    }

    private fun invalidatePreview() {
        externalHandoff.preview = null
        confirmedPreview = null
        val old = preview
        preview = null
        old?.done?.invoke(null)
    }

    fun previewEdit(expected: String, trip: NavigationTrip, done: (String?) -> Unit) {
        val frozen = trip.copy(waypoints = trip.waypoints.toList())
        onMain(onClosed = { done(null) }) {
            invalidatePreview()
            val outside = externalRoute()
            if (outside != null) {
                // External AMap can only plan after handoff. Show the exact ordered
                // stops for approval without claiming a calculated route or ETA.
                if (externalHandoff.handingOff || outside.key != expected || frozen.destination != outside.trip.destination ||
                    frozen == outside.trip || !NavigationHandoff.canHandoff(frozen)) {
                    done(null)
                } else {
                    externalHandoff.preview = ExternalPreview(outside, frozen, main.elapsedMs())
                    done("外部高德路线")
                }
                return@onMain
            }
            val active = session.snapshot.active
            val remaining = editableTrip()
            val origin = position()
            val adapter = sdk
            if (active == null || remaining == null || adapter == null || expected != activeTrip() ||
                frozen == remaining || frozen.waypoints.size > 4 || origin == null || !hasLocation() ||
                (frozen.waypoints + frozen.destination).any { it.coordinateSystem != NavigationCoordinateSystem.GCJ02 }) {
                done(null)
                return@onMain
            }
            val edit = MapEdit(active.identity, remaining, MapPlanRequest(
                java.util.UUID.randomUUID().toString(), frozen, origin, active.preference,
                requirements = active.requirements,
            ))
            val attempt = Preview(edit, done)
            preview = attempt
            // Handler timers pause during deep sleep. Check elapsed time at both authorization points.
            val requestedAtMs = main.elapsedMs()
            fun finish(route: MapRoute?) {
                if (preview !== attempt) return
                preview = null
                val now = main.elapsedMs()
                if (now - requestedAtMs !in 0L until PLAN_TIMEOUT_MS ||
                    route == null || route.id.isBlank() || !route.provenRequirements.containsAll(active.requirements) ||
                    expected != activeTrip() || editableTrip() != remaining) {
                    done(null)
                    return
                }
                val confirmed = ConfirmedPreview(edit, now)
                confirmedPreview = confirmed
                main.postDelayed({ if (confirmedPreview === confirmed) confirmedPreview = null }, EDIT_CONFIRMATION_MS)
                val time = route.seconds?.takeIf { it > 0 }?.let(::duration) ?: "时间未知"
                val length = route.meters?.takeIf { it > 0 }?.let(::distance) ?: "距离未知"
                done("$time · $length · ${active.preference.label}")
            }
            val accepted = runCatching {
                adapter.previewEdit(edit) { route -> onMain { finish(route) } }
            }.getOrDefault(false)
            if (!accepted) finish(null) else main.postDelayed({ finish(null) }, PLAN_TIMEOUT_MS)
        }
    }

    /** Bind the lookup to the exact map preview, even if a later preview has identical stops. */
    fun editVerification(expected: String, trip: NavigationTrip, ticket: InTripEditing.Ticket): (Boolean) -> String? {
        val embedded = confirmedPreview
        val outside = externalHandoff.preview
        return { verified ->
            val result = ticket.finish(verified) { failed ->
                if ((embedded == null && outside == null) ||
                    embedded !== confirmedPreview || outside !== externalHandoff.preview) {
                    failed()
                    "行程或预览已变更，请重新预览"
                } else {
                    commitEdit(expected, trip, failed)
                }
            }
            // A rejected verification must not leave a reusable map authorization.
            if (confirmedPreview === embedded) confirmedPreview = null
            if (externalHandoff.preview === outside) externalHandoff.preview = null
            result
        }
    }

    fun commitEdit(expected: String, trip: NavigationTrip, onFailure: () -> Unit = {}): String {
        val expired = "行程或预览已变更，请重新预览"
        if (!main.isMainThread()) return expired
        if (submitting != null) return "正在核对上次改线，请查看地图"
        externalHandoff.preview?.let { confirmation ->
            externalHandoff.preview = null
            val valid = TripEditPolicy.previewValid(
                confirmation.at, main.elapsedMs(), EDIT_CONFIRMATION_MS,
                sameRoute = confirmation.route === externalRoute() && confirmation.route.key == expected,
                sameTrip = confirmation.trip == trip,
            )
            if (!valid) return expired.also { onFailure() }
            // Consume the preview before crossing the URI boundary. Never stop first
            // and never mutate SDK state based on the external activity's acceptance.
            val authorization = operations.begin(TRIP_AUTHORIZATION)
            val result = try {
                handoff(authorization, confirmation.trip, authorization, confirmation.route)
            } finally {
                operations.finish(authorization, REJECTED)
            }
            if (result.status == NavigationActionStatus.FAILED) onFailure()
            return result.message
        }
        val confirmed = confirmedPreview ?: return expired
        confirmedPreview = null
        val edit = confirmed.edit
        val adapter = sdk ?: return expired.also { onFailure() }
        val valid = TripEditPolicy.previewValid(
            confirmed.confirmedAtMs, main.elapsedMs(), EDIT_CONFIRMATION_MS,
            sameRoute = expected == activeTrip() && session.snapshot.active?.identity == edit.previous,
            sameTrip = edit.request.trip == trip && editableTrip() == edit.remaining,
        )
        if (!valid || !hasLocation()) return expired.also { onFailure() }
        val attempt = Submission(edit, onFailure)
        submitting = attempt
        val accepted = runCatching { adapter.commitEdit(edit) }.getOrNull()
        // The provider can deliver a terminal receipt before returning from commitEdit.
        if (submitting !== attempt) return latest.message ?: UNKNOWN_EDIT
        if (accepted == false) {
            submitting = null
            onFailure()
            return "地图未受理改线，请重新预览"
        }
        main.postDelayed({
            if (submitting === attempt && session.snapshot.stopping == null) update(UNKNOWN_EDIT)
        }, PLAN_TIMEOUT_MS)
        return if (accepted == true) "已提交改线，等待地图确认" else UNKNOWN_EDIT
    }

    fun stopTrip(expected: String): String {
        if (closed || externalHandoff.uriOpener == null || activeTrip() != expected) return "导航行程已变更"
        if (!main.isMainThread()) {
            onMain { stopTrip(expected) }
            return "正在确认导航状态"
        }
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
        return latest.message ?: "正在确认导航状态"
    }

    private fun sendStop(record: PendingMapStart): String {
        val stopId = requireNotNull(record.stopId)
        val adapter = sdk ?: return UNKNOWN_START
        val identity = session.reserveStop(stopId) ?: return "正在确认导航状态"
        session.snapshot.search?.let {
            session.cancelSearch()
            operations.finish(it.operationId, CANCELLED)
        }
        // Persist the claim before crossing the port, even if the process dies during stop().
        if (!save(record.copy(stopTarget = identity))) return UNKNOWN_START
        invalidatePreview()
        val accepted = runCatching { adapter.stop(stopId, identity) }.getOrNull()
        if (accepted == true) submitting = null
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

    fun requestStop(rendered: NavigationRouteSnapshot): String =
        rendered.tripKey()?.let(::stopTrip) ?: "请在地图内确认并结束导航"

    fun report(message: String) { update(message) }

    // Handler deadlines can pause in deep sleep. Also check elapsed time when consuming
    // a response or resolving a displayed candidate, including off-main voice input.
    private data class SearchWindow(val operationId: String, val untilMs: Long)
    @Volatile private var searchWindow: SearchWindow? = null

    fun currentSearch(): MapSearch? {
        val window = searchWindow ?: return null
        return latest.snapshot.search?.takeIf {
            !closed && it.operationId == window.operationId && main.elapsedMs() < window.untilMs
        }
    }

    fun search(category: MapAlongCategory): String {
        val id = operations.begin(SEARCH)
        val adapter = sdk ?: return finish(id, UNSUPPORTED, "当前无法搜索高德路线沿途地点")
        val previous = session.snapshot.search
        val identity = session.beginSearch(id) ?: return finish(id, REJECTED, "当前没有可查询的活动路线")
        operations.finish(previous?.operationId, CANCELLED)
        searchWindow = SearchWindow(id, main.elapsedMs() + PLAN_TIMEOUT_MS)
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
            failSearch(id, identity, TIMEOUT)
        }, PLAN_TIMEOUT_MS)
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

    fun createMapView(context: Context): View? = runCatching { sdk?.createView(context) }.getOrNull()
    fun resumeMapView(view: View) { runCatching { sdk?.resumeView(view) } }
    fun pauseMapView(view: View) { runCatching { sdk?.pauseView(view) } }
    fun releaseMapView(view: View) { runCatching { sdk?.releaseView(view) } }

    fun mapAction(action: MapViewAction): String = executeMapAction(sdk, action, operations)

    fun mute(muted: Boolean): String = executeGuidanceMute(sdk, muted, operations)

    fun volume(percent: Int): String = executeGuidanceVolume(sdk, percent, operations) { guidanceVolumePercent = it }

    private fun finish(id: String, outcome: NavigationOutcome, message: String): String {
        operations.finish(id, outcome)
        return message
    }

    fun stopExternalFromVoice(): String {
        if (closed || recoveryBlocked || pending != null || activeTrip() != null) return "请在地图内确认并结束导航"
        val expected = externalTripKey()
        val result = AmapExitService.requestStop()
        if (expected != null && AmapExitService.enabled.value) onMain {
            if (externalHandoff.external?.key == expected) {
                clearExternal()
                update(result)
            }
        }
        return result
    }

    private fun recordUnavailable(operation: NavigationOperation, outcome: NavigationOutcome, message: String): String =
        finish(operations.begin(operation), outcome, message)

    /** Voice input can arrive off-main. Read-only answers use a coherent immutable snapshot. */
    fun mapCommand(expectedTrip: String?, text: String): String? = dispatchNavigationVoiceCommand(
        expectedTrip = expectedTrip,
        text = text,
        closed = closed,
        state = latest,
        elapsedMs = main::elapsedMs,
        currentGuidanceVolume = { guidanceVolumePercent },
        recordUnavailable = ::recordUnavailable,
        control = ::control,
        enqueue = ::enqueue,
        isActiveSearch = { activeSearch ->
            session.snapshot.active?.identity == activeSearch.identity &&
                session.snapshot.search?.operationId == activeSearch.operationId
        },
        requestStop = ::requestStop,
        cancelSearch = ::cancelSearch,
        search = ::search,
        mute = ::mute,
        volume = ::volume,
        mapAction = ::mapAction,
    )

    private fun control(
        state: NavigationRuntimeUi,
        operation: NavigationOperation,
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

    private fun enqueue(operation: NavigationOperation, isCurrent: () -> Boolean, action: () -> String): String {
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

    private fun failPlan(id: String) {
        if (session.planFailed(id)) completeSdkPlan(id, null)
    }

    private fun failSearch(id: String, identity: MapTripIdentity, outcome: NavigationOutcome) {
        val search = session.snapshot.search
        if (search?.operationId != id || search.identity != identity || search.results != null) return
        session.cancelSearch()
        operations.finish(id, outcome)
        update("暂未取得沿途地点")
    }

    private fun onMapEvent(event: NavigationMapEvent) = onMain {
        when (event) {
            is NavigationMapEvent.Routes -> {
                if (event.values.isEmpty()) {
                    failPlan(event.operationId)
                } else if (session.routes(event.operationId, event.values)) {
                    completeSdkPlan(event.operationId, session.snapshot.plan?.routes)
                }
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
                save(null)
                lastStart = NavigationActionResult(record.operationId, NavigationActionStatus.FAILED, "未启动导航")
                update(lastStart?.message)
            }
            is NavigationMapEvent.Progress -> {
                // A detached provider can first expose its verified path on a live guidance frame.
                if (session.snapshot.starting?.tripId == event.value.identity.tripId && session.snapshot.plan == null)
                    reconcile()
                if (session.progress(event.value)) {
                    update(keepMessage = !event.value.remainingVerified || latest.message != CHECKING_ROUTE)
                    if (!event.value.remainingVerified) invalidatePreview()
                    main.removeCallbacks(expireProgress)
                    main.postDelayed(expireProgress, 30_001)
                }
            }
            is NavigationMapEvent.RouteUnverified -> {
                val search = session.snapshot.search
                if (session.invalidateProgress(event.identity)) {
                    operations.finish(search?.operationId, CANCELLED)
                    update(if (submitting != null) UNKNOWN_EDIT else CHECKING_ROUTE)
                    invalidatePreview()
                }
            }
            is NavigationMapEvent.WaypointsPassed -> {
                val search = session.snapshot.search
                if (session.passed(event.previous, event.count)) {
                    operations.finish(search?.operationId, CANCELLED)
                    update(if (submitting != null) UNKNOWN_EDIT else "已更新剩余途经点")
                    invalidatePreview()
                }
            }
            is NavigationMapEvent.EditApplied -> {
                val search = session.snapshot.search
                if (submitting?.edit == event.edit && session.snapshot.stopping == null &&
                    event.observed.tripId == event.edit.previous.tripId &&
                    session.changeRoute(event.observed, event.pathId, event.edit.request.trip)) {
                    submitting = null
                    operations.finish(search?.operationId, CANCELLED)
                    update("已确认改线")
                }
            }
            is NavigationMapEvent.EditFailed -> {
                val attempt = submitting
                if (attempt != null && attempt.edit == event.edit && session.snapshot.stopping == null &&
                    event.observed.tripId == event.edit.previous.tripId &&
                    session.snapshot.active?.identity == event.observed) {
                    submitting = null
                    update("地图改线失败，请重新预览")
                    if (event.observed == event.edit.previous) attempt.onFailure()
                }
            }
            is NavigationMapEvent.RouteChanged -> {
                val search = session.snapshot.search
                if (session.changeRoute(event.previous, event.pathId)) {
                    operations.finish(search?.operationId, CANCELLED)
                    update(if (submitting == null) "高德已更新当前路线" else UNKNOWN_EDIT)
                    invalidatePreview()
                }
            }
            is NavigationMapEvent.Arrived -> {
                val search = session.snapshot.search
                if (session.arrived(event.identity)) {
                    operations.finish(search?.operationId, CANCELLED)
                    mapVisible = false
                    save(null)
                    submitting = null
                    update("已确认行程结束")
                    invalidatePreview()
                }
            }
            is NavigationMapEvent.SearchResults -> {
                val values = event.values
                val window = searchWindow
                if (window == null || window.operationId != event.operationId || main.elapsedMs() >= window.untilMs) {
                    failSearch(event.operationId, event.identity, TIMEOUT)
                } else if (values == null) {
                    failSearch(event.operationId, event.identity, FAILED)
                } else if (session.searchResults(event.operationId, event.identity, values)) {
                    val candidates = SearchWindow(event.operationId, main.elapsedMs() + SEARCH_RESULTS_MS)
                    searchWindow = candidates
                    main.postDelayed({
                        if (searchWindow === candidates && session.cancelSearch()) update(keepMessage = true)
                    }, SEARCH_RESULTS_MS)
                    operations.finish(event.operationId, if (values.isEmpty()) NO_RESULTS else SUCCEEDED)
                    update(if (values.isEmpty()) "这段剩余路线没有返回符合类别的地点" else null)
                }
            }
        }
    }

    private val expireProgress = Runnable { update(keepMessage = true) }

    private fun update(message: String? = null, keepMessage: Boolean = false) {
        if (closed) return
        val outside = externalRoute()
        val state = NavigationRuntimeUi(
            externalKey = outside?.key,
            externalTrip = outside?.trip?.let { it.copy(waypoints = it.waypoints.toList()) },
            sdkConfigured = key.isNotBlank(), embeddedEnabled = sdkEnabled,
            snapshot = session.snapshot.copy(plan = null),
            lastStart = lastStart,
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
        submitting = null
        operations.finishPending(UNKNOWN)
        main.clear()
        val active = session.snapshot.active
        session.close()
        runCatching {
            if (pending != null) sdk?.detachForRecovery(active) else sdk?.close()
        }
        sdk = null
        sdkEnabled = false
    }

    companion object {
        private const val UNKNOWN_START = "导航状态未知，请到地图确认，暂不能再次启动"
        private const val UNKNOWN_EDIT = "改线结果未知，请在地图中确认"
        private const val CHECKING_ROUTE = "正在核对剩余路线"
        private const val PLAN_TIMEOUT_MS = 12_000L
        private const val EDIT_CONFIRMATION_MS = 60_000L
        private const val EXTERNAL_MEMORY_MS = 4 * 60 * 60 * 1000L
        private const val SEARCH_RESULTS_MS = 30_000L
        fun distance(meters: Int) = formatNavigationDistance(meters)
        fun duration(seconds: Int) = formatNavigationDuration(seconds)
    }
}
