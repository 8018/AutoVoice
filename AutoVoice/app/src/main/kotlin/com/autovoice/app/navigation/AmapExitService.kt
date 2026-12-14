package com.autovoice.app.navigation

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** No continuous observation. A short, single-use request is created only by a winning stop intent. */
class AmapExitService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var pending = false

    override fun onServiceConnected() {
        current = this
        connected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = cancel()

    private fun cancel() {
        handler.removeCallbacksAndMessages(null)
        pending = false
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

    // The voice interaction window can be above the map. Never search through another app.
    private fun mapRoot(): AccessibilityNodeInfo? {
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
            !getSystemService(PowerManager::class.java).isInteractive) return null
        val active = rootInActiveWindow
        if (active?.packageName?.toString() == AmapExitPolicy.PACKAGE) return active
        if (active?.packageName?.toString() != packageName) return null
        for (window in windows.sortedByDescending { it.layer }) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = window.root ?: return null
            if (root.packageName?.toString() == packageName) continue
            return root.takeIf { it.packageName?.toString() == AmapExitPolicy.PACKAGE }
        }
        return null
    }

    private fun AccessibilityNodeInfo.usable() =
        packageName?.toString() == AmapExitPolicy.PACKAGE && isEnabled && isVisibleToUser

    private fun exitButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        fun valid(node: AccessibilityNodeInfo) = node.usable() && node.isClickable &&
            AmapExitPolicy.exit(node.packageName?.toString(), node.viewIdResourceName, node.contentDescription?.toString())
        val byId = root.findAccessibilityNodeInfosByViewId(AmapExitPolicy.EXIT_ID).filter(::valid)
        if (byId.isNotEmpty()) return byId.singleOrNull()
        return root.findAccessibilityNodeInfosByText(AmapExitPolicy.EXIT_DESCRIPTION).singleOrNull(::valid)
    }

    private fun confirmation(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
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

    private fun finish(message: String? = null) {
        pending = false
        if (message != null) Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun begin(deadline: Long) {
        if (current !== this || pending || SystemClock.uptimeMillis() >= deadline) return
        pending = true
        val clicked = runCatching {
            val root = mapRoot() ?: return@runCatching false
            val button = exitButton(root) ?: return@runCatching false
            button.refresh() && button.usable() && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
        if (!clicked) return finish("未找到退出按钮，请在高德导航页面重试")
        checkDialog(deadline)
    }

    private fun checkDialog(deadline: Long) {
        handler.postDelayed({
            if (!pending || current !== this) return@postDelayed
            if (SystemClock.uptimeMillis() >= deadline) return@postDelayed finish()
            val root = runCatching { mapRoot() }.getOrNull() ?: return@postDelayed finish()
            val button = runCatching { confirmation(root) }.getOrNull()
            if (button == null) checkDialog(deadline)
            else {
                val sent = runCatching {
                    button.refresh() && button.usable() && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }.getOrDefault(false)
                finish(if (sent) null else "请在高德确认退出导航")
            }
        }, 220L)
    }

    companion object {
        @Volatile private var current: AmapExitService? = null
        private val connected = MutableStateFlow(false)
        internal val enabled = connected.asStateFlow()

        internal fun requestStop(): String {
            val service = current ?: return "请在无障碍设置中开启飞飞的高德导航退出服务"
            val deadline = SystemClock.uptimeMillis() + 2500L
            service.handler.post { service.begin(deadline) }
            return "正在请求高德结束导航"
        }
    }
}
