package com.autovoice.business.navigation

import com.autovoice.navigation.TripEditPolicy
import com.autovoice.business.api.TaskKey

data class ExternalRoute(
    val id: String,
    val revision: Long,
    val trip: NavigationTrip,
    val sentAt: Long,
) {
    val key: String = "$id:$revision:handoff"
}

private data class ExternalPreview(val route: ExternalRoute, val trip: NavigationTrip, val at: Long)

fun interface EditEvidencePort {
    suspend fun valid(identity: TaskKey, item: EditEvidence): Boolean
}

interface EditScheduler {
    fun elapsedMs(): Long
    fun isMainThread(): Boolean
    fun postDelayed(task: Runnable, delayMs: Long)
    fun dispatch(onClosed: () -> Unit, action: () -> Unit)
}

/** Owns one-shot permissions and correlates map receipts. All transitions run on the map dispatcher. */
class NavigationEditCoordinator(
    private val session: NavigationRouteSession,
    private val main: EditScheduler,
    private val map: () -> NavigationMapPort?,
    private val position: () -> NavigationTarget?,
    private val hasLocation: () -> Boolean,
    private val activeTrip: () -> String?,
    private val verifiedTrip: () -> NavigationTrip?,
    private val externalRoute: () -> ExternalRoute?,
    private val handingOff: () -> Boolean,
    private val submitExternal: (NavigationTrip, ExternalRoute, () -> Boolean) -> NavigationActionResult,
    private val update: (String) -> Unit,
    private val message: () -> String?,
    private val duration: (Int) -> String,
    private val distance: (Int) -> String,
) {
    companion object {
        const val UNKNOWN_EDIT = "改线结果未知，请在地图中确认"
        private const val EDIT_CONFIRMATION_MS = 60_000L
    }

    private var externalPreview: ExternalPreview? = null
    val pending get() = submitting != null
    fun restore(edit: MapEdit?) { submitting = edit?.let { Submission(it) {} } }
    private fun onMain(onClosed: () -> Unit = {}, action: () -> Unit) = main.dispatch(onClosed, action)

    /** Capture the authorization immediately, before dispatching the asynchronous lookup. */
    fun prepareVerification(
        expected: String, trip: NavigationTrip, evidence: List<EditEvidence>,
        identity: TaskKey, ticket: InTripEditing.Ticket, port: EditEvidencePort,
    ): suspend () -> String? {
        val finish = editVerification(expected, trip, ticket)
        return verify@{
            for (item in evidence) {
                if (!ticket.pending()) return@verify null
                if (!port.valid(identity, item)) return@verify finish(false)
            }
            finish(true)
        }
    }

    private data class Preview(val edit: MapEdit, val done: (String?) -> Unit)
    private data class ConfirmedPreview(val edit: MapEdit, val confirmedAtMs: Long)
    private var preview: Preview? = null
    private var confirmedPreview: ConfirmedPreview? = null
    private class Submission(val edit: MapEdit, val onFailure: () -> Unit)
    @Volatile private var submitting: Submission? = null

    fun editableTrip(): NavigationTrip? {
        externalRoute()?.trip?.let { return it.copy(waypoints = it.waypoints.toList()) }
        if (pending) return null
        return verifiedTrip()?.let { it.copy(waypoints = it.waypoints.toList()) }
    }

    fun invalidatePreview() {
        previewGeneration++
        externalPreview = null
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
                if (handingOff() || outside.key != expected || frozen.destination != outside.trip.destination ||
                    frozen == outside.trip || !NavigationHandoff.canHandoff(frozen)) {
                    done(null)
                } else {
                    externalPreview = ExternalPreview(outside, frozen, main.elapsedMs())
                    done("外部高德路线")
                }
                return@onMain
            }
            val active = session.snapshot.active
            val remaining = editableTrip()
            val origin = position()
            val adapter = map()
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
                if (now - requestedAtMs !in 0L until NavigationTiming.PLAN_TIMEOUT_MS ||
                    route == null || route.id.isBlank() || !route.provenRequirements.containsAll(active.requirements) ||
                    expected != activeTrip() || editableTrip() != remaining) {
                    done(null)
                    return
                }
                val confirmed = ConfirmedPreview(edit, now)
                confirmedPreview = confirmed
                main.postDelayed({ if (confirmedPreview === confirmed) confirmedPreview = null }, EDIT_CONFIRMATION_MS)
                val time = route.seconds?.takeIf { it > 0 }?.let(duration) ?: "时间未知"
                val length = route.meters?.takeIf { it > 0 }?.let(distance) ?: "距离未知"
                done("$time · $length · ${active.preference.label}")
            }
            val accepted = runCatching {
                adapter.previewEdit(edit) { route -> onMain { finish(route) } }
            }.getOrDefault(false)
            if (!accepted) finish(null) else main.postDelayed({ finish(null) }, NavigationTiming.PLAN_TIMEOUT_MS)
        }
    }

    /** Bind the lookup to the exact map preview, even if a later preview has identical stops. */
    fun editVerification(expected: String, trip: NavigationTrip, ticket: InTripEditing.Ticket): (Boolean) -> String? {
        val embedded = confirmedPreview
        val outside = externalPreview
        return { verified ->
            val result = ticket.finish(verified) { failed ->
                if ((embedded == null && outside == null) ||
                    embedded !== confirmedPreview || outside !== externalPreview) {
                    failed()
                    "行程或预览已变更，请重新预览"
                } else {
                    commitEdit(expected, trip, failed, ticket.authorized)
                }
            }
            // A rejected verification must not leave a reusable map authorization.
            if (confirmedPreview === embedded) confirmedPreview = null
            if (externalPreview === outside) externalPreview = null
            result
        }
    }

    fun commitEdit(expected: String, trip: NavigationTrip, onFailure: () -> Unit = {}): String =
        commitEdit(expected, trip, onFailure) { true }

    private var preparing = false
    private var previewGeneration = 0L

    private fun commitEdit(
        expected: String, trip: NavigationTrip, onFailure: () -> Unit, authorized: () -> Boolean,
    ): String {
        val expired = "行程或预览已变更，请重新预览"
        if (!main.isMainThread()) return expired.also { onFailure() }
        if (preparing || submitting != null) return "正在核对上次改线，请查看地图"
        externalPreview?.let { confirmation ->
            externalPreview = null
            fun valid() = confirmation.route === externalRoute() && authorized() && TripEditPolicy.previewValid(
                confirmation.at, main.elapsedMs(), EDIT_CONFIRMATION_MS,
                sameRoute = confirmation.route.key == expected,
                sameTrip = confirmation.trip == trip,
            )
            if (!valid()) return expired.also { onFailure() }
            // Consume the preview before crossing the URI boundary. Never stop first
            // and never mutate SDK state based on the external activity's acceptance.
            val result = submitExternal(confirmation.trip, confirmation.route, ::valid)
            if (result.status == NavigationActionStatus.FAILED) onFailure()
            return result.message
        }
        val confirmed = confirmedPreview ?: return expired
        confirmedPreview = null
        val edit = confirmed.edit
        val adapter = map() ?: return expired.also { onFailure() }
        val generation = previewGeneration
        val attempt = Submission(edit, onFailure)
        fun valid() = runCatching {
            hasLocation() && verifiedTrip() == edit.remaining && expected == activeTrip() && authorized() &&
                TripEditPolicy.previewValid(
                    confirmed.confirmedAtMs, main.elapsedMs(), EDIT_CONFIRMATION_MS,
                    sameRoute = session.snapshot.active?.identity == edit.previous && session.snapshot.stopping == null,
                    sameTrip = edit.request.trip == trip,
                ) && map() === adapter && generation == previewGeneration && submitting == null
        }.getOrDefault(false)
        var claimed = false
        var offered = true
        preparing = true
        val accepted = try {
            if (!valid()) false else runCatching {
                adapter.commitEdit(edit) {
                    if (!offered) false else {
                        offered = false
                        claimed = valid()
                        if (claimed) submitting = attempt
                        claimed
                    }
                }
            }.getOrNull()
        } finally {
            offered = false
            preparing = false
        }
        if (!claimed) return expired.also { onFailure() }
        // The provider can deliver a terminal receipt before returning from commitEdit.
        if (submitting !== attempt) return message() ?: UNKNOWN_EDIT
        if (accepted == false) {
            submitting = null
            onFailure()
            return "地图未受理改线，请重新预览"
        }
        main.postDelayed({
            if (submitting === attempt && session.snapshot.stopping == null) update(UNKNOWN_EDIT)
        }, NavigationTiming.PLAN_TIMEOUT_MS)
        return if (accepted == true) "已提交改线，等待地图确认" else UNKNOWN_EDIT
    }

    fun applied(event: NavigationMapEvent.EditApplied, cancelSearch: (String?) -> Unit) {
        val search = session.snapshot.search
        if (submitting?.edit != event.edit || session.snapshot.stopping != null ||
            event.observed.tripId != event.edit.previous.tripId ||
            !session.changeRoute(event.observed, event.pathId, event.edit.request.trip)) return
        submitting = null
        cancelSearch(search?.operationId)
        update("已确认改线")
    }

    fun failed(event: NavigationMapEvent.EditFailed) {
        val attempt = submitting ?: return
        if (attempt.edit != event.edit || session.snapshot.stopping != null ||
            event.observed.tripId != event.edit.previous.tripId ||
            session.snapshot.active?.identity != event.observed) return
        submitting = null
        update("地图改线失败，请重新预览")
        if (event.observed == event.edit.previous) attempt.onFailure()
    }
}
