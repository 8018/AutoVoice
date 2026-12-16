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
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** No continuous observation. Only a confirmed multi-stop handoff or an explicit stop can initiate polling. */
class AmapExitService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var pending = false
    private var starting = false
    private var startStage = "waiting"
    private var restoreOverlay: (() -> Unit)? = null

    override fun onServiceConnected() {
        current = this
        connected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = cancel()

    private fun cancel() {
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
    private fun tap(node: AccessibilityNodeInfo, first: Boolean): Boolean {
        val active = mapRoot() ?: return false
        val target = (if (first) exitButton(active) else confirmation(active)) ?: return false
        if (active.windowId != node.windowId || target != node) return false
        return gestureAt(target)
    }

    private fun gestureAt(target: AccessibilityNodeInfo): Boolean {
        val bounds = Rect().also(target::getBoundsInScreen)
        if (bounds.isEmpty) return false
        val path = Path().apply { moveTo(bounds.exactCenterX(), bounds.exactCenterY()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80)).build()
        return dispatchGesture(gesture, null, null)
    }

    private fun finish(message: String? = null) {
        pending = false
        starting = false
        val restore = restoreOverlay
        restoreOverlay = null
        runCatching { restore?.invoke() }
        if (message != null) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun begin(deadline: Long) {
        if (current !== this || pending || SystemClock.uptimeMillis() >= deadline) return
        pending = true
        restoreOverlay = runCatching { AssistantService.suspendOverlay?.invoke() }.getOrNull()
        Log.i(TAG, "request overlaySuppressed=" + (restoreOverlay != null))
        handler.postDelayed({ poll(deadline, AmapExitPolicy.Stage.FIND, 0) }, 400L)
    }

    private fun startButton(root: AccessibilityNodeInfo, policy: AmapStartPolicy): AccessibilityNodeInfo? {
        startStage = "guidance_visible"
        if (exitButton(root) != null) return null
        startStage = "button_missing_or_ambiguous"
        val button = root.findAccessibilityNodeInfosByText("开始导航").singleOrNull {
            it.usable() && policy.startControl(it.contentDescription?.toString(), it.isClickable)
        } ?: return null
        startStage = "route_mismatch"
        val labels = listOf("起点，", "终点，", "途经点").flatMap(root::findAccessibilityNodeInfosByText)
            .distinct().filter { it.usable() }.mapNotNull { node ->
                val name = node.contentDescription?.toString() ?: node.text?.toString() ?: return@mapNotNull null
                val bounds = Rect().also(node::getBoundsInScreen)
                if (bounds.isEmpty) null else AmapStartPolicy.Label(name, bounds.top)
            }
        if (!policy.matches(labels)) return null
        startStage = "matched"
        return button
    }

    private fun pollStart(policy: AmapStartPolicy, valid: () -> Boolean) {
        if (!starting || current !== this) return
        if (!valid()) {
            Log.i(TAG, "start cancelled: stale route")
            return finish()
        }
        val fallback = "请在高德核对路线并手动开始导航"
        if (policy.expired(SystemClock.elapsedRealtime())) {
            Log.i(TAG, "start timeout stage=$startStage")
            return finish(fallback)
        }
        val previous = startStage
        startStage = "no_foreground_map"
        val unlocked = interactive()
        val root = if (unlocked) runCatching { rootInActiveWindow }.getOrNull() else null
        val foreground = root?.packageName?.toString()
        if (!policy.observeForeground(unlocked, foreground)) {
            Log.i(TAG, "start cancelled: foreground changed or locked")
            return finish()
        }
        val button = runCatching {
            root?.takeIf { foreground == AmapExitPolicy.PACKAGE }?.let { startButton(it, policy) }
        }.onFailure { startStage = "lookup_error" }.getOrNull()
        val now = SystemClock.elapsedRealtime()
        if (previous != startStage) Log.i(TAG, "start stage=$startStage elapsedMs=${policy.elapsed(now)}")
        fun again() {
            handler.postDelayed({ pollStart(policy, valid) }, policy.pollDelay(SystemClock.elapsedRealtime()))
        }
        if (!policy.observe(now, button?.windowId) || button == null) return again()
        // AMap can rebuild its route cards while loading. Re-check everything before
        // consuming permission. A transient missing button never spends the one tap.
        val ready = runCatching {
            val active = mapRoot() ?: return@runCatching false
            active.windowId == button.windowId && startButton(active, policy) == button &&
                button.refresh() && button.usable() && valid()
        }.getOrDefault(false)
        val checkedAt = SystemClock.elapsedRealtime()
        if (!policy.claim(checkedAt, if (ready) button.windowId else null)) return again()
        val clicked = runCatching { gestureAt(button) }.getOrDefault(false)
        Log.i(TAG, "start gesture accepted=$clicked elapsedMs=${policy.elapsed(checkedAt)}")
        handler.postDelayed({ verifyStart(policy, valid, button, clicked) }, 500L)
    }

    private fun verifyStart(policy: AmapStartPolicy, valid: () -> Boolean,
                            original: AccessibilityNodeInfo, accepted: Boolean) {
        if (!starting || current !== this) return
        if (!valid()) return finish()
        val same = runCatching {
            val active = mapRoot() ?: return@runCatching false
            active.windowId == original.windowId && startButton(active, policy) == original &&
                original.refresh() && original.usable() && valid()
        }.getOrDefault(false)
        val now = SystemClock.elapsedRealtime()
        when (policy.retry(now, if (same) original.windowId else null)) {
            AmapStartPolicy.Retry.WAIT ->
                handler.postDelayed({ verifyStart(policy, valid, original, accepted) }, 500L)
            AmapStartPolicy.Retry.STOP -> {
                Log.i(TAG, "start retry skipped samePreview=$same stage=$startStage")
                finish(if (!accepted && same) "请在高德手动开始导航" else null)
            }
            AmapStartPolicy.Retry.TAP -> {
                val retried = runCatching { gestureAt(original) }.getOrDefault(false)
                Log.i(TAG, "start retry accepted=$retried elapsedMs=${policy.elapsed(now)}")
                finish(if (retried) null else "请在高德手动开始导航")
            }
        }
    }

    private fun outsideGuidance(root: AccessibilityNodeInfo): Boolean {
        fun has(label: String) = root.findAccessibilityNodeInfosByText(label)
            .any { it.usable() && it.text?.toString() == label }
        return root.findAccessibilityNodeInfosByViewId("${AmapExitPolicy.PACKAGE}:id/tab_name_v2")
            .any { it.usable() && it.text?.toString() == "首页" } ||
            (has("导航") && has("路线"))
    }

    private fun poll(deadline: Long, stage: AmapExitPolicy.Stage, observations: Int) {
        if (!pending || current !== this) return
        val now = SystemClock.uptimeMillis()
        val root = runCatching { mapRoot() }.getOrNull()
        val exit = root?.let { runCatching { exitButton(it) }.getOrNull() }
        val confirm = if (stage != AmapExitPolicy.Stage.FIND && root != null)
            runCatching { confirmation(root) }.getOrNull() else null
        val outside = stage != AmapExitPolicy.Stage.FIND && root != null && exit == null && confirm == null &&
            runCatching { outsideGuidance(root) }.getOrDefault(false)
        val step = AmapExitPolicy.next(stage, now >= deadline, root != null, exit != null, confirm != null, outside, observations)
        if (step != AmapExitPolicy.Step.WAIT) Log.i(TAG, "stage=$stage step=$step")
        fun again(next: AmapExitPolicy.Stage, count: Int = 0) {
            handler.postDelayed({ poll(deadline, next, count) }, 180L)
        }
        when (step) {
            AmapExitPolicy.Step.WAIT -> again(stage, if (outside) observations + 1 else 0)
            AmapExitPolicy.Step.EXIT, AmapExitPolicy.Step.CONFIRM -> {
                val first = step == AmapExitPolicy.Step.EXIT
                val node = (if (first) exit else confirm) ?: return finish("高德页面已变化，请重试")
                val clicked = runCatching {
                    node.refresh() && node.usable() &&
                        tap(node, first)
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

        internal fun requestStart(stops: List<String>, valid: () -> Boolean): Boolean {
            val service = current ?: return false
            if (Looper.myLooper() != Looper.getMainLooper() || !valid()) return false
            if (service.starting) service.cancel()
            if (service.pending) return false
            val policy = AmapStartPolicy.forHandoff(stops, SystemClock.elapsedRealtime())
            service.pending = true
            service.starting = true
            service.startStage = "waiting"
            Log.i(TAG, "start requested waypoints=${stops.size - 1}")
            service.restoreOverlay = runCatching { AssistantService.suspendOverlay?.invoke() }.getOrNull()
            service.handler.postDelayed({ service.pollStart(policy, valid) }, 700L)
            return true
        }

        internal fun requestStop(): String {
            val service = current ?: return "请在无障碍设置中开启小麦的高德导航辅助服务"
            val deadline = SystemClock.uptimeMillis() + 5000L
            service.handler.post {
                if (service.starting) service.cancel()
                service.begin(deadline)
            }
            return "正在请求高德结束导航"
        }
    }
}
