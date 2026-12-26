package com.autovoice.app.navigation

import com.autovoice.app.navigation.NavigationOperation.URI_SUBMIT
import com.autovoice.app.navigation.NavigationOutcome.FAILED
import com.autovoice.app.navigation.NavigationOutcome.HANDED_OFF
import com.autovoice.app.navigation.NavigationOutcome.SUCCEEDED
import com.autovoice.app.navigation.NavigationOutcome.UNKNOWN
import com.autovoice.voicebusiness.navigation.NavigationActionError
import com.autovoice.voicebusiness.navigation.NavigationActionResult
import com.autovoice.voicebusiness.navigation.NavigationActionStatus
import com.autovoice.voicebusiness.navigation.NavigationHandoff
import com.autovoice.voicebusiness.navigation.NavigationTrip
import java.util.UUID

internal data class ExternalRoute(
    val id: String,
    val revision: Long,
    val trip: NavigationTrip,
    val sentAt: Long,
) {
    val key: String = "$id:$revision:handoff"
}

internal data class ExternalPreview(val route: ExternalRoute, val trip: NavigationTrip, val at: Long)

/**
 * Coordinates external AMap URI handoff, bounded trip memory, and external route previews.
 */
internal class ExternalNavigationHandoff(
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
    var preview: ExternalPreview? = null
    var handingOff: Boolean = false
        private set

    fun route(): ExternalRoute? = external?.takeIf {
        !isBlocked() && main.elapsedMs() - it.sentAt in 0L until memoryMs
    }

    fun tripKey(): String? = route()?.key

    fun clear() {
        external = null
        preview = null
    }

    fun forget(expected: String): String {
        if (!main.isMainThread() || handingOff || external?.key != expected) return "行程记录已变化"
        clear()
        return "已清除行程记录，不影响高德导航".also { onStateChanged(it, false) }
    }

    fun handoff(
        operationId: String,
        trip: NavigationTrip,
        authorization: String,
        previous: ExternalRoute? = null,
        rejected: (String, String) -> NavigationActionResult,
    ): NavigationActionResult {
        val open = uriOpener ?: return rejected(operationId, "行程已变更，请重新确认")
        if (handingOff || isBlocked() || (previous != null && previous !== route())) {
            return rejected(operationId, "行程已变更，请重新确认")
        }
        if (!NavigationHandoff.canHandoff(trip)) {
            return rejected(operationId, "外部地图无法使用这些途经点，请重新选择")
        }
        val uri = NavigationHandoff.handoffUri(trip)
        handingOff = true
        preview = null
        operations.finish(authorization, SUCCEEDED)
        val id = operations.begin(URI_SUBMIT)
        val result = try {
            if (open(uri)) {
                if (!isBlocked()) remember(trip, previous)
                operations.finish(id, HANDED_OFF)
                val activeRoute = route()
                val automatic = activeRoute != null && trip.waypoints.isNotEmpty() &&
                    AmapExitService.requestStart(
                        trip.waypoints.map { it.name } + trip.destination.name,
                        restore = if (previous == null) null else ({ check(open(uri)) }),
                    ) { route() === activeRoute }
                NavigationActionResult(
                    operationId,
                    NavigationActionStatus.HANDED_OFF,
                    when {
                        automatic -> "已交给高德，正在核对途经点并尝试开始导航"
                        trip.waypoints.isNotEmpty() && !AmapExitService.enabled.value ->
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
            onRecoveryBlocked()
            clear()
            operations.finish(id, UNKNOWN)
            NavigationActionResult(operationId, NavigationActionStatus.UNKNOWN, unknownStartMessage)
        } finally {
            handingOff = false
        }
        return result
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
