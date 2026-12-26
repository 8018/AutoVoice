package com.autovoice.app.navigation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.app.KeyguardManager
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.autovoice.app.AssistantService
import com.autovoice.business.navigation.ExternalRouteRestore
import com.autovoice.app.navigation.AmapStartJournal.Stage
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** No continuous observation. Only a confirmed multi-stop handoff or an explicit stop can initiate polling. */
class AmapExitService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var pending = false
    private var starting = false
    private val journal by lazy { AmapStartJournal(this) }
    private var restoreOverlay: (() -> Unit)? = null

    override fun onServiceConnected() {
        current = this
        connected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = cancel()

    private fun cancel() {
        if (starting) journal.record(Stage.CANCELLED)
        handler.removeCallbacksAndMessages(null)
        finish()
    }

    private fun disconnect() {
        cancel()
        if (current === this) {
            current = null
            connected.value = false
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    // Wait for an actual foreground map. Never click through an overlay or a different app.
    private fun interactive() = !getSystemService(KeyguardManager::class.java).isKeyguardLocked &&
        getSystemService(PowerManager::class.java).isInteractive

    private fun mapRoot(): AccessibilityNodeInfo? {
        if (!interactive()) return null
        return rootInActiveWindow?.takeIf { it.packageName?.toString() == AmapExitPolicy.PACKAGE }
    }

    private fun AccessibilityNodeInfo.usable() =
        packageName?.toString() == AmapExitPolicy.PACKAGE && isEnabled && isVisibleToUser

    private fun exitButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        fun valid(node: AccessibilityNodeInfo) = node.usable() && node.isClickable &&
            AmapExitPolicy.exit(node.packageName?.toString(), node.viewIdResourceName, node.contentDescription?.toString())
        val described = root.findAccessibilityNodeInfosByText(AmapExitPolicy.EXIT_DESCRIPTION).filter(::valid)
        if (described.isNotEmpty()) return described.singleOrNull()
        return root.findAccessibilityNodeInfosByViewId(AmapExitPolicy.EXIT_ID).singleOrNull(::valid)
    }

    private fun confirmation(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        // The bottom bar's positive label is not clickable. Its parent also covers Cancel.
        val positive = root.findAccessibilityNodeInfosByViewId(AmapExitPolicy.POSITIVE_ID)
            .filter { it.usable() && AmapExitPolicy.positiveBar(it.packageName?.toString(),
                it.viewIdResourceName, it.text?.toString() ?: it.contentDescription?.toString()) }
        if (positive.isNotEmpty()) return positive.singleOrNull()
        val close = root.findAccessibilityNodeInfosByText("关闭导航")
            .filter { it.usable() && it.isClickable && AmapExitPolicy.closeLabel(it.packageName?.toString(),
                it.text?.toString(), it.contentDescription?.toString()) }
        if (close.isNotEmpty()) return close.singleOrNull()
        val prompts = root.findAccessibilityNodeInfosByText("导航").filter { it.usable() && !it.isClickable }
        for (prompt in prompts) {
            val question = (prompt.text ?: prompt.contentDescription)?.toString() ?: continue
            if (!AmapExitPolicy.confirm(prompt.packageName?.toString(), question, "确定")) continue
            var scope = prompt.parent
            repeat(3) {
                val group = scope ?: return@repeat
                val targets = mutableSetOf<AccessibilityNodeInfo>()
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                queue.add(group)
                var remaining = 48
                while (queue.isNotEmpty() && remaining-- > 0) {
                    val node = queue.removeFirst()
                    if (!node.usable()) continue
                    val label = (node.text ?: node.contentDescription)?.toString().orEmpty()
                    if (node != prompt && AmapExitPolicy.confirm(node.packageName?.toString(), question, label)) {
                        val target = if (node.isClickable) node else node.parent
                        if (target != null && target.usable() && target.isClickable && target != group) targets.add(target)
                    }
                    for (i in 0 until node.childCount.coerceAtMost(48)) node.getChild(i)?.let(queue::add)
                }
                if (queue.isNotEmpty()) return null
                if (targets.isNotEmpty()) return targets.singleOrNull()
                scope = group.parent
            }
        }
        return null
    }

    // AMap accepts ACTION_CLICK on its exit wrapper without acting on it.
    private fun tap(node: AccessibilityNodeInfo, first: Boolean, authorization: AmapExitPolicy.Authorization): Boolean {
        val active = mapRoot() ?: return false
        val target = (if (first) exitButton(active) else confirmation(active)) ?: return false
        if (active.windowId != node.windowId || target != node) return false
        return gestureAt(target) { authorization.valid(SystemClock.elapsedRealtime()) }
    }

    private fun gestureAt(target: AccessibilityNodeInfo, valid: () -> Boolean): Boolean {
        val bounds = Rect().also(target::getBoundsInScreen)
        if (bounds.isEmpty) return false
        val path = Path().apply { moveTo(bounds.exactCenterX(), bounds.exactCenterY()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80)).build()
        return valid() && dispatchGesture(gesture, null, null)
    }

    private fun finish(message: String? = null) {
        pending = false
        starting = false
        val restore = restoreOverlay
        restoreOverlay = null
        runCatching { restore?.invoke() }
        if (message != null) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun begin(authorization: AmapExitPolicy.Authorization) {
        if (current !== this || pending || !authorization.valid(SystemClock.elapsedRealtime())) return
        pending = true
        restoreOverlay = runCatching { AssistantService.suspendOverlay?.invoke() }.getOrNull()
        Log.i(TAG, "request overlaySuppressed=" + (restoreOverlay != null))
        handler.postDelayed({ poll(authorization, AmapExitPolicy.Stage.FIND, 0) }, 400L)
    }

    private data class Preview(val stage: Stage, val button: AccessibilityNodeInfo? = null)

    private fun preview(root: AccessibilityNodeInfo, policy: AmapStartPolicy): Preview {
        if (exitButton(root) != null) return Preview(Stage.GUIDANCE)
        // The vendor text index may return only a non-clickable child, or omit
        // content descriptions entirely. Inspect its wrapper and both labels.
        val indexed = linkedSetOf<AccessibilityNodeInfo>()
        for (word in listOf("开始导航", "起点", "终点", "途经", "途径")) {
            root.findAccessibilityNodeInfosByText(word).forEach { node ->
                indexed.add(node)
                node.parent?.let(indexed::add)
            }
        }
        val quick = inspect(indexed, policy)
        if (quick.button != null || quick.stage == Stage.AMBIGUOUS_BUTTON) return quick

        // During AMap card rendering, wrappers can be absent from the text index.
        // Never authorize an incomplete/oversized tree or a different app's nodes.
        val tree = linkedSetOf(root)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.childCount > 128 || tree.size > 480) return Preview(Stage.TREE_LIMIT)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                if (child.packageName?.toString() == AmapExitPolicy.PACKAGE && tree.add(child)) queue.add(child)
            }
        }
        val result = inspect(tree, policy)
        return if (result.button == null) result else Preview(Stage.TREE_MATCH, result.button)
    }

    private fun inspect(nodes: Set<AccessibilityNodeInfo>, policy: AmapStartPolicy): Preview {
        val buttons = linkedSetOf<AccessibilityNodeInfo>()
        val labels = mutableListOf<AmapStartPolicy.Label>()
        for (node in nodes) {
            if (!node.isVisibleToUser || node.packageName?.toString() != AmapExitPolicy.PACKAGE) continue
            val description = node.contentDescription?.toString()
            val text = node.text?.toString()
            if (description.isNullOrBlank() && text.isNullOrBlank()) continue
            val bounds = Rect().also(node::getBoundsInScreen)
            if (bounds.isEmpty) continue
            // Disabled route text can still describe the visible header during loading.
            // Only a visible, enabled control may receive a gesture.
            for (label in setOfNotNull(description, text)) labels += AmapStartPolicy.Label(label, bounds.top)
            if (!node.isEnabled) continue
            if (AmapExitPolicy.exit(AmapExitPolicy.PACKAGE, node.viewIdResourceName, description))
                return Preview(Stage.GUIDANCE)
            if (!policy.startControl(description?.takeIf { it.isNotBlank() } ?: text, true)) continue
            if (node.isClickable) {
                buttons.add(node)
            } else {
                val parent = node.parent ?: continue
                if (!parent.usable() || !parent.isClickable) continue
                val parentName = parent.contentDescription?.toString()?.takeIf { it.isNotBlank() }
                    ?: parent.text?.toString()
                if (policy.startControl(parentName, true)) buttons.add(parent)
                // Never tap the center of an unnamed parent that may span the bottom bar.
                else if (parentName.isNullOrBlank()) buttons.add(node)
            }
        }
        if (buttons.isEmpty()) return Preview(Stage.NO_BUTTON)
        val button = buttons.singleOrNull() ?: return Preview(Stage.AMBIGUOUS_BUTTON)
        return when (policy.header(labels)) {
            AmapStartPolicy.Header.PARKING_REDIRECT -> Preview(Stage.PARKING_REDIRECT)
            AmapStartPolicy.Header.MATCH -> Preview(Stage.MATCH, button)
            AmapStartPolicy.Header.INCOMPLETE -> Preview(Stage.INCOMPLETE)
            AmapStartPolicy.Header.ORDER_OR_NAME -> Preview(Stage.ORDER_OR_NAME)
            AmapStartPolicy.Header.COUNT -> Preview(Stage.COUNT)
            AmapStartPolicy.Header.INVALID -> Preview(Stage.INVALID)
        }
    }

    // Redrawing the route cards can replace a node without changing its visual target.
    // Always dispatch against the fresh node after checking the complete preview again.
    private fun verifiedButton(original: AccessibilityNodeInfo, policy: AmapStartPolicy): Preview {
        val root = mapRoot()?.takeIf { it.windowId == original.windowId } ?: return Preview(Stage.NO_MAP)
        val page = preview(root, policy)
        val fresh = page.button ?: return page
        val before = Rect().also(original::getBoundsInScreen)
        if (!fresh.refresh() || !fresh.usable() || before.isEmpty || Rect().also(fresh::getBoundsInScreen) != before)
            return Preview(Stage.RECHECK)
        return page
    }

    private fun pollStart(policy: AmapStartPolicy, valid: () -> Boolean, restore: ExternalRouteRestore?) {
        if (!starting || current !== this) return
        if (!valid()) {
            journal.record(Stage.CANCELLED)
            return finish()
        }
        if (policy.expired(SystemClock.elapsedRealtime())) {
            journal.record(Stage.TIMEOUT)
            return finish("请在高德核对路线并手动开始导航")
        }
        val unlocked = interactive()
        val root = if (unlocked) runCatching { rootInActiveWindow }.getOrNull() else null
        val foreground = root?.packageName?.toString()
        if (!policy.observeForeground(unlocked, foreground)) {
            journal.record(Stage.LOCKED_OR_LEFT)
            return finish()
        }
        val page = if (root == null || foreground != AmapExitPolicy.PACKAGE) Preview(Stage.NO_MAP)
            else runCatching { preview(root, policy) }.getOrDefault(Preview(Stage.LOOKUP_ERROR))
        journal.record(page.stage)
        if (page.stage == Stage.GUIDANCE) return finish()
        val button = page.button
        fun again() {
            handler.postDelayed({ pollStart(policy, valid, restore) }, policy.pollDelay(SystemClock.elapsedRealtime()))
        }
        // AMap may substitute a nearby parking lot during a replan. Reopen the
        // confirmed URI once, never tap on a substituted destination.
        val redirect = if (page.stage == Stage.PARKING_REDIRECT) root?.windowId else null
        if (restore != null && policy.restoreOnce(SystemClock.elapsedRealtime(), redirect) && valid()) {
            journal.record(Stage.RESTORE_ROUTE)
            if (!valid() || policy.expired(SystemClock.elapsedRealtime())) return finish()
            val restored = runCatching {
                restore.reopen { valid() && !policy.expired(SystemClock.elapsedRealtime()) && starting && current === this }
            }.getOrNull()
            journal.record(when (restored) {
                true -> Stage.RESTORE_SENT
                false -> Stage.RESTORE_REJECTED
                null -> Stage.RESTORE_UNKNOWN
            })
            if (restored != true) return finish("高德已更改终点，请手动核对路线")
            return again()
        }
        if (!policy.observe(SystemClock.elapsedRealtime(), button?.windowId) || button == null) return again()
        val finalPage = runCatching { verifiedButton(button, policy) }.getOrDefault(Preview(Stage.LOOKUP_ERROR))
        val ready = finalPage.button?.takeIf { valid() }
        if (ready == null) journal.record(finalPage.stage)
        if (!policy.claim(SystemClock.elapsedRealtime(), ready?.windowId) || ready == null) return again()
        val clicked = runCatching { gestureAt(ready) { valid() && policy.withinDeadline(SystemClock.elapsedRealtime()) } }.getOrDefault(false)
        journal.record(if (clicked) Stage.FIRST_SENT else Stage.FIRST_REJECTED)
        handler.postDelayed({ verifyStart(policy, valid, ready) }, 500L)
    }

    private fun verifyStart(policy: AmapStartPolicy, valid: () -> Boolean,
                            original: AccessibilityNodeInfo, afterRetry: Boolean = false) {
        if (!starting || current !== this) return
        if (!valid()) {
            journal.record(Stage.CANCELLED)
            return finish()
        }
        val page = runCatching { verifiedButton(original, policy) }.getOrDefault(Preview(Stage.LOOKUP_ERROR))
        val fresh = page.button?.takeIf { valid() }
        if (fresh == null) journal.record(page.stage)
        if (afterRetry) {
            journal.record(if (fresh == null) Stage.PREVIEW_GONE else Stage.PREVIEW_STILL_VISIBLE)
            return finish(if (fresh != null) "请在高德手动开始导航" else null)
        }
        when (policy.retry(SystemClock.elapsedRealtime(), fresh?.windowId)) {
            AmapStartPolicy.Retry.WAIT ->
                handler.postDelayed({ verifyStart(policy, valid, original) }, 500L)
            AmapStartPolicy.Retry.STOP -> {
                journal.record(Stage.RETRY_SKIPPED)
                finish(if (fresh != null) "请在高德手动开始导航" else null)
            }
            AmapStartPolicy.Retry.TAP -> {
                if (fresh == null) return finish()
                val retried = runCatching { gestureAt(fresh) { valid() && policy.withinDeadline(SystemClock.elapsedRealtime()) } }.getOrDefault(false)
                journal.record(if (retried) Stage.RETRY_SENT else Stage.RETRY_REJECTED)
                if (!retried) return finish("请在高德手动开始导航")
                handler.postDelayed({ verifyStart(policy, valid, fresh, afterRetry = true) }, 900L)
            }
        }
    }

    private fun outsideGuidance(root: AccessibilityNodeInfo): Boolean {
        fun has(label: String) = root.findAccessibilityNodeInfosByText(label)
            .any { it.usable() && it.text?.toString() == label }
        return root.findAccessibilityNodeInfosByViewId("${AmapExitPolicy.PACKAGE}:id/tab_name_v2")
            .any { it.usable() && it.text?.toString() == "首页" } ||
            (has("导航") && has("路线")) ||
            // Exiting a route/plan handoff returns to the preview, not necessarily the home tab.
            onRoutePreview(root)
    }

    // The vendor text index can omit the route header and the button wrapper.
    private fun onRoutePreview(root: AccessibilityNodeInfo): Boolean {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var start = false
        var destination = false
        var visited = 0
        while (queue.isNotEmpty() && ++visited <= 480) {
            val node = queue.removeFirst()
            if (node.packageName?.toString() != AmapExitPolicy.PACKAGE) continue
            if (node.isVisibleToUser) {
                val label = node.contentDescription?.toString().orEmpty()
                if (label.startsWith("终点，")) destination = true
                if (node.isEnabled && (label == "开始导航，按钮" || node.text?.toString() == "开始导航")) start = true
                if (start && destination) return true
            }
            for (index in 0 until node.childCount.coerceAtMost(128))
                node.getChild(index)?.let { queue.add(it) }
        }
        return false
    }

    private fun poll(authorization: AmapExitPolicy.Authorization, stage: AmapExitPolicy.Stage, observations: Int) {
        if (!pending || current !== this) return
        if (!authorization.valid(SystemClock.elapsedRealtime())) return finish()
        val root = runCatching { mapRoot() }.getOrNull()
        val exit = root?.let { runCatching { exitButton(it) }.getOrNull() }
        val confirm = if (stage != AmapExitPolicy.Stage.FIND && root != null)
            runCatching { confirmation(root) }.getOrNull() else null
        val outside = stage != AmapExitPolicy.Stage.FIND && root != null && exit == null && confirm == null &&
            runCatching { outsideGuidance(root) }.getOrDefault(false)
        val step = AmapExitPolicy.next(stage, !authorization.valid(SystemClock.elapsedRealtime()),
            root != null, exit != null, confirm != null, outside, observations)
        if (step != AmapExitPolicy.Step.WAIT) Log.i(TAG, "stage=$stage step=$step")
        fun again(next: AmapExitPolicy.Stage, count: Int = 0) {
            handler.postDelayed({ poll(authorization, next, count) }, 180L)
        }
        when (step) {
            AmapExitPolicy.Step.WAIT -> again(stage, if (outside) observations + 1 else 0)
            AmapExitPolicy.Step.EXIT, AmapExitPolicy.Step.CONFIRM -> {
                val first = step == AmapExitPolicy.Step.EXIT
                val node = (if (first) exit else confirm) ?: return finish("高德页面已变化，请重试")
                val clicked = runCatching {
                    node.refresh() && node.usable() &&
                        tap(node, first, authorization)
                }.getOrDefault(false)
                Log.i(TAG, "action=$step accepted=$clicked")
                if (clicked) again(if (first) AmapExitPolicy.Stage.VERIFY else AmapExitPolicy.Stage.CONFIRMED)
                else finish("未能点击高德的退出按钮，请手动确认")
            }
            AmapExitPolicy.Step.GONE -> finish("高德导航已结束")
            AmapExitPolicy.Step.FAILED -> finish(when {
                root == null -> "高德未在前台，请打开导航页面重试"
                stage == AmapExitPolicy.Stage.FIND -> "没有找到高德退出导航按钮"
                else -> "未能确认导航已结束，请查看高德"
            })
        }
    }

    companion object {
        private const val TAG = "AmapExit"
        @Volatile private var current: AmapExitService? = null
        private val connected = MutableStateFlow(false)
        internal val enabled = connected.asStateFlow()

        internal fun configured(context: android.content.Context): Boolean {
            val service = android.content.ComponentName(context, AmapExitService::class.java)
            return android.provider.Settings.Secure.getString(context.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?.split(':')?.any { android.content.ComponentName.unflattenFromString(it) == service } == true
        }

        internal fun requestStart(stops: List<String>, restore: ExternalRouteRestore? = null, valid: () -> Boolean): Boolean {
            val service = current ?: return false
            if (Looper.myLooper() != Looper.getMainLooper() || !valid()) return false
            if (service.starting) service.cancel()
            if (service.pending) {
                service.journal.record(Stage.BUSY)
                return false
            }
            val policy = AmapStartPolicy.forHandoff(stops, SystemClock.elapsedRealtime())
            service.pending = true
            service.starting = true
            service.journal.record(Stage.REQUEST, stops.size - 1)
            service.restoreOverlay = runCatching { AssistantService.suspendOverlay?.invoke() }.getOrNull()
            service.handler.postDelayed({ service.pollStart(policy, valid, restore) }, 700L)
            return true
        }

        internal fun requestStop(currentTarget: () -> Boolean = { true }): String {
            val service = current ?: return "高德导航辅助未连接，请在无障碍设置中开启或重新开启小麦的高德导航辅助服务"
            val authorization = AmapExitPolicy.Authorization(SystemClock.elapsedRealtime(), currentTarget)
            service.handler.post {
                if (service !== current || !authorization.valid(SystemClock.elapsedRealtime())) return@post
                if (service.starting) service.cancel()
                service.begin(authorization)
            }
            return "正在请求高德结束导航"
        }
    }
}
