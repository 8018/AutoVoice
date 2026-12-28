package com.autovoice.app.ui

import com.autovoice.app.theme.AutoVoiceColors
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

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
    val chatMode: Boolean = false,
)

internal enum class SetupAction {
    EXIT_CHAT, MIC, ASSISTANT, ENABLE_WAKE, STOP_WAKE, POWER, TRY_WINDOW, START_INPUT, FINISH_INPUT,
    ACCESSIBILITY, TOGGLE_PERMISSIONS, LOCATION, FILES
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AssistantSetupPanel(
    state: AssistantSetupState,
    onAction: (SetupAction) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Card 1: Primary Assistant & Wake Control
        CockpitCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val isListening = state.recording || (state.active && state.enabled && state.wakeListening && state.pauseReason == null)
                val dotColor = when {
                    !state.micGranted -> AutoVoiceColors.StatusError
                    state.pauseReason != null -> AutoVoiceColors.StatusWarning
                    isListening -> AutoVoiceColors.StatusActive
                    state.active && state.enabled -> AutoVoiceColors.StatusThinking
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                XiaomaiAvatar(
                    size = 44.dp,
                    active = isListening,
                    accentColor = dotColor,
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = if (state.active) "系统语音助手" else "应用内语音",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = when {
                            !state.micGranted -> "需要麦克风权限以开启语音交互"
                            state.active && !state.enabled -> "后台唤醒关闭，仍可使用系统助手入口"
                            state.active && state.pauseReason != null -> "监听已暂停，${state.pauseReason}"
                            state.active && state.wakeListening -> "正在监听「小麦小麦」或「你好麦麦」"
                            state.active -> "正在启动唤醒"
                            else -> "应用内语音仅在本页可见时启用"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (!state.micGranted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (!state.micGranted) {
                Button(
                    onClick = { onAction(SetupAction.MIC) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(vertical = 12.dp),
                ) {
                    Text("允许麦克风访问", fontWeight = FontWeight.SemiBold)
                }
            }

            // Primary voice actions
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (state.chatMode) {
                    Button(onClick = { onAction(SetupAction.EXIT_CHAT) }) { Text("结束闲聊") }
                } else if (state.active) {
                    Button(
                        enabled = state.micGranted,
                        onClick = { onAction(SetupAction.TRY_WINDOW) },
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp),
                    ) {
                        Text("试说一句", fontWeight = FontWeight.SemiBold)
                    }
                    FilledTonalButton(
                        onClick = { onAction(if (state.enabled) SetupAction.STOP_WAKE else SetupAction.ENABLE_WAKE) },
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
                    ) {
                        Text(if (state.enabled) "停止后台唤醒" else "开启后台唤醒")
                    }
                } else if (state.micGranted) {
                    Button(
                        enabled = state.engineReady,
                        onClick = {
                            onAction(if (state.recording) SetupAction.FINISH_INPUT else SetupAction.START_INPUT)
                        },
                        shape = CircleShape,
                        colors = if (state.recording) {
                            ButtonDefaults.buttonColors(
                                containerColor = AutoVoiceColors.XiaomaiMint,
                                contentColor = AutoVoiceColors.XiaomaiInk,
                            )
                        } else {
                            ButtonDefaults.buttonColors()
                        },
                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = if (state.recording) "说完了" else "应用内试说",
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                OutlinedButton(
                    onClick = { onAction(SetupAction.ASSISTANT) },
                    shape = CircleShape,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    Text(if (state.active) "已设为默认助手 · 管理" else "设为默认语音助手")
                }
            }

            if (state.active) {
                if (state.message.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = state.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
                Text(
                    text = "锁屏时暂停使用麦克风，解锁后自动恢复。可从通知停止。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.enabled) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "解锁后仍显示暂停？可在通知中恢复监听，或检查系统是否限制了后台运行。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(
                            onClick = { onAction(SetupAction.POWER) },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                        ) {
                            Text("查看应用耗电管理")
                        }
                    }
                }
            }
        }

        // Card 2: Navigation Accessibility & Optional Permissions
        CockpitCard(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            val amapDotColor = when {
                state.canExitAmap -> AutoVoiceColors.StatusActive
                state.amapConfigured -> AutoVoiceColors.StatusWarning
                else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(amapDotColor),
                )
                TextButton(
                    onClick = { onAction(SetupAction.ACCESSIBILITY) },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                ) {
                    Text(
                        when {
                            state.canExitAmap -> "高德导航辅助已连接 · 管理"
                            state.amapConfigured -> "高德导航辅助已断开 · 重新连接"
                            else -> "开启外部高德导航辅助"
                        },
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            if (!state.canExitAmap && state.amapConfigured) {
                Text(
                    text = "系统开关已打开，但服务未连接。请在无障碍设置里关闭再开启「小麦 · 高德导航辅助」。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else if (!state.canExitAmap) {
                Text(
                    text = "在无障碍设置中选择「小麦 · 高德导航辅助」。确认多站路线后可自动点击开始导航，也可语音退出导航。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            TextButton(
                onClick = { onAction(SetupAction.TOGGLE_PERMISSIONS) },
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
            ) {
                Text("导航定位与离线资源权限")
            }
            if (state.permissionsExpanded) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FilledTonalButton(
                        onClick = { onAction(SetupAction.LOCATION) },
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    ) {
                        Text("允许导航定位")
                    }
                    if (state.showFileAccess) {
                        OutlinedButton(
                            onClick = { onAction(SetupAction.FILES) },
                            shape = CircleShape,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        ) {
                            Text("管理讯飞离线资源文件访问")
                        }
                    }
                }
            }
        }
    }
}
