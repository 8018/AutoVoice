package com.autovoice.business.navigation

import com.autovoice.business.navigation.MapOperation.START
import com.autovoice.business.navigation.MapOutcome.REJECTED
import com.autovoice.business.navigation.MapOutcome.FAILED
import com.autovoice.business.navigation.MapOutcome.HANDED_OFF
import com.autovoice.business.navigation.MapOutcome.SUCCEEDED
import com.autovoice.business.navigation.MapOutcome.UNKNOWN
import java.util.UUID

/**
 * Coordinates external AMap URI handoff, bounded trip memory, and external route previews.
 */
internal class ExternalNavigationHandoff(
    private val assistance: ExternalMapAssistance,
    private val main: NavigationDispatcher,
    private val operations: NavigationOperationTracker,
    private val isBlocked: () -> Boolean,
    private val onStateChanged: (message: String?, keepMessage: Boolean) -> Unit,
    private val onRecoveryBlocked: () -> Unit,
    private val memoryMs: Long,
    private val unknownStartMessage: String,
) {
    @Volatile var uriOpener: ((String) -> Boolean)? = null
    @Volatile var external: ExternalRoute? = null
        private set
    // Keep this identity after clearing the visible trip on a stop request.
    @Volatile var handoffToken = Any()
        private set
    var invalidatePreview: () -> Unit = {}
    var handingOff: Boolean = false
        private set

    fun route(): ExternalRoute? = external?.takeIf {
        !isBlocked() && main.elapsedMs() - it.sentAt in 0L until memoryMs
    }

    fun tripKey(): String? = route()?.key

    fun clear() {
        external = null
        invalidatePreview()
    }

    fun forget(expected: String): String {
        if (!main.isMainThread() || handingOff || external?.key != expected) return "行程记录已变化"
        clear()
        return "已清除行程记录，不影响高德导航".also { onStateChanged(it, false) }
    }

    fun handoff(
        operationId: String,
        trip: NavigationTrip,
        uri: String,
        authorization: String,
        stillValid: () -> Boolean,
        previous: ExternalRoute? = null,
        rejected: (String, String) -> NavigationActionResult,
    ): NavigationActionResult {
        val open = uriOpener ?: return rejected(operationId, "行程已变更，请重新确认")
        if (handingOff || isBlocked() || (previous != null && previous !== route())) {
            return rejected(operationId, "行程已变更，请重新确认")
        }
        handingOff = true
        var id: String? = null
        var submitted = false
        return try {
            invalidatePreview()
            operations.finish(authorization, SUCCEEDED)
            id = operations.begin(START)
            val now = main.elapsedMs()
            // Invalidation, reporting and recorder capture can synchronously retire this lease.
            if (!stillValid() || (previous != null && previous !== route()) || isBlocked() || open !== uriOpener) {
                return rejected(operationId, "行程已变更，请重新确认")
            }
            operations.submittingUri(id, now)
            handoffToken = Any()
            submitted = true
            if (open(uri)) {
                if (!isBlocked()) remember(trip, previous)
                operations.finish(id, HANDED_OFF)
                val activeRoute = route()
                val automatic = activeRoute != null && trip.waypoints.isNotEmpty() &&
                    assistance.requestStart(
                        trip.waypoints.map { it.name } + trip.destination.name,
                        restore = if (previous == null) null else ({ check(open(uri)) }),
                    ) { route() === activeRoute }
                NavigationActionResult(
                    operationId,
                    NavigationActionStatus.HANDED_OFF,
                    when {
                        automatic -> "已交给高德，正在核对途经点并尝试开始导航"
                        trip.waypoints.isNotEmpty() && !assistance.enabled ->
                            "已交给外部地图，高德导航辅助未连接，请手动开始导航"
                        else -> "已交给外部地图，请在地图中确认"
                    },
                )
            } else {
                operations.finish(id, FAILED)
                NavigationActionResult(
                    operationId,
                    NavigationActionStatus.FAILED,
                    "无法打开外部地图",
                    NavigationActionError.MAP_OPEN_FAILED,
                )
            }
        } catch (_: Exception) {
            if (!submitted) return rejected(operationId, "行程已变更，请重新确认")
            onRecoveryBlocked()
            clear()
            operations.finish(id, UNKNOWN)
            NavigationActionResult(operationId, NavigationActionStatus.UNKNOWN, unknownStartMessage)
        } finally {
            if (!submitted) operations.finish(id, REJECTED)
            handingOff = false
        }
    }

    private fun remember(trip: NavigationTrip, previous: ExternalRoute?) {
        val next = ExternalRoute(
            previous?.id ?: "external-${UUID.randomUUID()}",
            (previous?.revision ?: 0L) + 1,
            trip,
            main.elapsedMs(),
        )
        external = next
        val expected = next.key
        main.postDelayed({
            if (external?.key == expected) {
                clear()
                onStateChanged(null, true)
            }
        }, memoryMs)
    }
}
