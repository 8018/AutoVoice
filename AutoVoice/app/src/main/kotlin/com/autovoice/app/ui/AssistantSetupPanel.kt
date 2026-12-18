package com.autovoice.app.ui

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

internal data class AssistantSetupState(
    val micGranted: Boolean,
    val active: Boolean,
    val enabled: Boolean,
    val wakeListening: Boolean,
    val message: String,
    val engineReady: Boolean,
    val recording: Boolean,
    val permissionsExpanded: Boolean,
    val showFileAccess: Boolean,
    val canExitAmap: Boolean = false,
    val pauseReason: String? = null,
    val amapConfigured: Boolean = false,
)

internal enum class SetupAction {
    MIC, ASSISTANT, ENABLE_WAKE, STOP_WAKE, POWER, TRY_WINDOW, START_INPUT, FINISH_INPUT,
    ACCESSIBILITY, TOGGLE_PERMISSIONS, LOCATION, FILES
}

@Composable
internal fun AssistantSetupPanel(
    state: AssistantSetupState,
    onAction: (SetupAction) -> Unit,
) {
    if (!state.micGranted) {
        Button(onClick = { onAction(SetupAction.MIC) }) {
            Text("允许麦克风访问")
        }
    }
    Button(onClick = { onAction(SetupAction.ASSISTANT) }) {
        Text(if (state.active) "已设为默认助手 · 管理" else "设为默认语音助手")
    }
    if (state.active) {
        Text(when {
            !state.enabled -> "后台唤醒关闭，仍可使用系统助手入口"
            state.pauseReason != null -> "监听已暂停，${state.pauseReason}"
            state.wakeListening -> "正在监听「小麦小麦」或「你好麦麦」"
            else -> "正在启动唤醒"
        })
        Text("锁屏时暂停使用麦克风，解锁后自动恢复。可从通知停止。")
        Button(onClick = { onAction(if (state.enabled) SetupAction.STOP_WAKE else SetupAction.ENABLE_WAKE) }) {
            Text(if (state.enabled) "停止后台唤醒" else "开启后台唤醒")
        }
        if (state.message.isNotBlank()) Text(state.message)
        if (state.enabled) {
            Text("解锁后仍显示暂停？可在通知中恢复监听，或检查系统是否限制了后台运行。")
            TextButton(onClick = { onAction(SetupAction.POWER) }) { Text("查看应用耗电管理") }
        }
        Button(enabled = state.micGranted, onClick = { onAction(SetupAction.TRY_WINDOW) }) { Text("试说一句") }
    } else if (state.micGranted) {
        Text("应用内语音仅在本页可见时启用")
        Button(enabled = state.engineReady, onClick = {
            onAction(if (state.recording) SetupAction.FINISH_INPUT else SetupAction.START_INPUT)
        }) { Text(if (state.recording) "说完了" else "应用内试说") }
    }
    TextButton(onClick = { onAction(SetupAction.ACCESSIBILITY) }) {
        Text(when {
            state.canExitAmap -> "高德导航辅助已连接 · 管理"
            state.amapConfigured -> "高德导航辅助已断开 · 重新连接"
            else -> "开启外部高德导航辅助"
        })
    }
    if (!state.canExitAmap && state.amapConfigured)
        Text("系统开关已打开，但服务未连接。请在无障碍设置里关闭再开启「小麦 · 高德导航辅助」。")
    else if (!state.canExitAmap) Text("在无障碍设置中选择「小麦 · 高德导航辅助」。确认多站路线后可自动点击开始导航，也可语音退出导航。")
    TextButton(onClick = { onAction(SetupAction.TOGGLE_PERMISSIONS) }) { Text("导航定位与离线资源权限") }
    if (state.permissionsExpanded) {
        TextButton(onClick = {
            onAction(SetupAction.LOCATION)
        }) { Text("允许导航定位") }
        if (state.showFileAccess) {
            TextButton(onClick = { onAction(SetupAction.FILES) }) { Text("管理讯飞离线资源文件访问") }
        }
    }
}
