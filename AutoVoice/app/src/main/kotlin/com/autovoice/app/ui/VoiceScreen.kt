package com.autovoice.app.ui

import com.autovoice.app.theme.AutoVoiceColors
import com.autovoice.business.climate.ClimateAction
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.autovoice.app.presentation.DemoMode
import com.autovoice.app.presentation.UiState
import com.autovoice.app.presentation.VoiceUiPhase
import com.autovoice.app.health.ComponentHealthPanel
import com.autovoice.business.navigation.SavedPlaceEdit
import com.autovoice.business.navigation.SavedPlaceKind

internal const val CHAT_MODE_HINT = "可以说“用日语聊”，也可切换中文、英语、泰语或韩语。说“退出闲聊”结束。"

/** 语音交互首页。设置是二级页面，首页只展示真实状态与已有操作。 */
@Composable
fun VoiceScreen(
    state: UiState,
    onModeChange: (DemoMode) -> Unit,
    onSelectDoa: (Int) -> Unit = {},
    onWeakNetworkChange: (Boolean) -> Unit,
    onSubmitText: (String) -> Boolean,
    onClimate: (ClimateAction) -> Unit = {},
    onSaveCurrentNavigationPlace: (SavedPlaceKind) -> Unit,
    onDeleteSavedNavigationPlace: (SavedPlaceKind) -> Unit,
    onConfirmSavedNavigationPlace: (SavedPlaceEdit) -> Unit,
    onCancelSavedNavigationPlace: (SavedPlaceEdit) -> Unit,
    onRefreshSavedPlaces: () -> Unit,
    onDismissTravelGuide: (String) -> Unit,
    navigationPanel: @Composable () -> Unit = {},
    assistant: @Composable () -> Unit = {},
    systemAssistant: Boolean = false,
    cloudSettings: @Composable (Boolean) -> Unit = {},
) {
    if (!state.assemblyReady) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            cloudSettings(true)
            assistant()
            navigationPanel()
            CockpitCard {
                Text("语音暂未就绪", style = MaterialTheme.typography.titleLarge)
                if (state.capabilities.summary.isNotBlank()) {
                    Text(
                        state.capabilities.summary,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ComponentHealthPanel(state.componentHealth, alwaysExpanded = true)
            }
        }
        return
    }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Header(
            chatMode = state.chatMode,
            chatReady = state.chatReady,
            sessionState = state.sessionState,
            cloudPending = state.cloudPending,
            recording = state.recording,
            settingsOpen = settingsOpen,
            onToggleSettings = { settingsOpen = !settingsOpen; if (settingsOpen) onRefreshSavedPlaces() },
        )
        if (state.chatMode) {
            Text(if (state.chatReady) CHAT_MODE_HINT else "连接后请再说一次。", style = MaterialTheme.typography.bodyMedium)
        }
        cloudSettings(settingsOpen)
        state.chatError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        assistant()
        navigationPanel()
        if (settingsOpen) {
            SavedNavigationPlacesSection(state.savedPlaces, onSaveCurrentNavigationPlace, onDeleteSavedNavigationPlace)
            SettingsSection(
                mode = state.mode,
                weakNetwork = state.weakNetwork,
                onModeChange = onModeChange,
                onWeakNetworkChange = onWeakNetworkChange,
            )
            ComponentHealthPanel(state.componentHealth)
        } else if (!systemAssistant) {
            // Voice Conversation & Command Stage
            VoiceStageCard(
                state = state,
                onSubmitText = onSubmitText,
            )

            // Cockpit Vehicle Control Deck
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "车辆概览",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    state.locationHint?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                VehiclePanel(state.vehicle, Modifier.fillMaxWidth())
                ClimatePanel(state.vehicle.climate, onClimate)
                DoaZoneCard(
                    selectedDoa = state.simulatedDoa,
                    onSelectDoa = onSelectDoa,
                )
            }

            state.savedPlaces.message?.let { message ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }
            WakeGuidance(state)
        }
        if (state.capabilities.summary.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = state.capabilities.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }
    }
    state.savedPlaces.edit?.let { edit ->
        SavedNavigationPlaceConfirmation(edit, onConfirmSavedNavigationPlace, onCancelSavedNavigationPlace)
    }
    if (!systemAssistant && state.travelGuide.visible) {
        val guide = state.travelGuide
        val dismiss = { onDismissTravelGuide(guide.turnId) }
        Dialog(
            onDismissRequest = dismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            GuideReader(guide, dismiss)
        }
    }
}

@Composable
private fun VoiceStageCard(
    state: UiState,
    onSubmitText: (String) -> Boolean,
) {
    val isLive = state.recording || state.sessionState in listOf(VoiceUiPhase.LISTENING, VoiceUiPhase.SPEAKING)
    val isThinking = state.cloudPending || state.sessionState in listOf(VoiceUiPhase.UNDERSTANDING, VoiceUiPhase.EXECUTING)

    CockpitCard(
        borderColor = if (isLive) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
        },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            InteractionHeadline(state, Modifier.weight(1f))
            if (isLive || isThinking) {
                VoiceWaveIndicator(
                    active = isLive,
                    thinking = isThinking,
                    color = if (isThinking) AutoVoiceColors.StatusThinking else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(width = 28.dp, height = 18.dp),
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

        ConversationCard(state)

        TextInputCard(
            enabled = state.capabilities.canSubmitText && !state.chatMode && !state.recording,
            error = state.textInputError,
            onSubmit = onSubmitText,
        )
    }
}

@Composable
private fun DoaZoneCard(
    selectedDoa: Int,
    onSelectDoa: (Int) -> Unit,
) {
    CockpitCard {
        Text(
            text = "模拟音区",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("主驾", "副驾", "左后", "右后").forEachIndexed { index, label ->
                val selected = selectedDoa == index + 1
                FilterChip(
                    selected = selected,
                    onClick = { onSelectDoa(index + 1) },
                    label = { Text(label) },
                    shape = CircleShape,
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun TextInputCard(enabled: Boolean, error: String?, onSubmit: (String) -> Boolean) {
    var text by rememberSaveable { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("输入文字指令") },
                singleLine = true,
                enabled = enabled,
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                ),
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = { if (onSubmit(text)) text = "" },
                enabled = enabled && text.isNotBlank(),
                shape = RoundedCornerShape(16.dp),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
            ) {
                Text("发送", fontWeight = FontWeight.SemiBold)
            }
        }
        if (error != null) {
            Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun InteractionHeadline(state: UiState, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = if (state.chatMode) "陪你聊会天" else when (state.sessionState) {
                VoiceUiPhase.IDLE -> "你好，小麦在这里"
                VoiceUiPhase.LISTENING -> "我在听，请说"
                VoiceUiPhase.UNDERSTANDING -> "正在理解你的意思"
                VoiceUiPhase.EXECUTING -> "正在为你处理"
                VoiceUiPhase.SPEAKING -> "正在回复你"
            },
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = when {
                state.chatMode && !state.chatReady -> "请稍候。"
                state.chatMode -> "直接说话就可以继续聊。"
                state.recording -> "正在接收语音。"
                state.wakeListening && state.openMicBargeInAvailable -> "说“小麦小麦”或“你好麦麦”唤醒，播报时可直接打断。"
                state.wakeListening -> "说“小麦小麦”或“你好麦麦”开始。"
                else -> "语音能力正在准备。"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ConversationCard(state: UiState) {
    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(min = 132.dp),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "最近一次对话",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                state.lastWinner?.let { winner ->
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Text(
                            text = "${winner}胜出",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        )
                    }
                }
            }
            state.lastRecognizedText?.takeIf { it.isNotBlank() }?.let { recognized ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "你说：$recognized",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
            ReplyBody(
                text = state.lastReplyText?.takeIf { it.isNotBlank() }
                    ?: if (state.sessionState == VoiceUiPhase.IDLE) "唤醒后，我会在这里回复你。"
                    else state.sessionState.displayName(),
                turn = state.documentTurn,
                complete = state.documentComplete,
                claim = state.revealClaim,
            )
        }
    }
}

@Composable
private fun WakeGuidance(state: UiState) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)),
        ) {
            Text(
                text = when {
                    state.chatMode && !state.chatReady -> "等待连接"
                    state.chatMode -> "持续聆听中"
                    state.wakeListening -> "小麦小麦 / 你好麦麦"
                    else -> "等待语音就绪"
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun Header(
    chatMode: Boolean,
    chatReady: Boolean,
    sessionState: VoiceUiPhase,
    cloudPending: Boolean,
    recording: Boolean,
    settingsOpen: Boolean,
    onToggleSettings: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!settingsOpen) {
            XiaomaiAvatar(
                size = 38.dp,
                active = recording || sessionState != VoiceUiPhase.IDLE,
                accentColor = sessionState.dotColor(),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = if (chatMode) "闲聊模式" else if (settingsOpen) "设置" else "AutoVoice",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = if (settingsOpen) "模式与设备配置" else "小麦车载语音助手",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!settingsOpen || chatMode) {
            val isIdle = sessionState == VoiceUiPhase.IDLE
            StatusPill(
                label = if (chatMode && !chatReady) "正在连接"
                else if (chatMode && sessionState != VoiceUiPhase.SPEAKING) "正在听"
                else if (cloudPending && sessionState == VoiceUiPhase.UNDERSTANDING) "处理中…"
                else sessionState.displayName(),
                dotColor = sessionState.dotColor(),
                containerColor = if (isIdle) {
                    MaterialTheme.colorScheme.surfaceContainer
                } else {
                    MaterialTheme.colorScheme.primaryContainer
                },
                contentColor = if (isIdle) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onPrimaryContainer
                },
            )
        }
        FilledTonalButton(
            onClick = onToggleSettings,
            shape = CircleShape,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Text(if (settingsOpen) "返回" else "设置", fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun SettingsSection(
    mode: DemoMode,
    weakNetwork: Boolean,
    onModeChange: (DemoMode) -> Unit,
    onWeakNetworkChange: (Boolean) -> Unit,
) {
    CockpitCard {
        Text(
            text = "识别模式",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "在线模式可使用云端语音服务；离线模式仅使用本地能力。切换模式会重建语音连接。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = mode == DemoMode.DEMO_FULL,
                onClick = { onModeChange(DemoMode.DEMO_FULL) },
                label = { Text(DemoMode.DEMO_FULL.label) },
                shape = CircleShape,
            )
            FilterChip(
                selected = mode == DemoMode.DEMO_OFFLINE,
                onClick = { onModeChange(DemoMode.DEMO_OFFLINE) },
                label = { Text(DemoMode.DEMO_OFFLINE.label) },
                shape = CircleShape,
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "模拟弱网（云端延迟 3s）",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "弱网模拟仅供调试，正常使用请保持关闭。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = weakNetwork, onCheckedChange = onWeakNetworkChange)
        }
    }
}

/** 会话阶段展示文案。 */
private fun VoiceUiPhase.displayName(): String = when (this) {
    VoiceUiPhase.IDLE -> "空闲"
    VoiceUiPhase.LISTENING -> "聆听中…"
    VoiceUiPhase.UNDERSTANDING -> "理解中…"
    VoiceUiPhase.EXECUTING -> "执行中…"
    VoiceUiPhase.SPEAKING -> "播报中…"
}

private fun VoiceUiPhase.dotColor(): Color = when (this) {
    VoiceUiPhase.IDLE -> AutoVoiceColors.StatusIdleLight
    VoiceUiPhase.LISTENING -> AutoVoiceColors.StatusListening
    VoiceUiPhase.UNDERSTANDING, VoiceUiPhase.EXECUTING -> AutoVoiceColors.StatusThinking
    VoiceUiPhase.SPEAKING -> AutoVoiceColors.StatusActive
}
