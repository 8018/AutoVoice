package com.autovoice.app

import com.autovoice.app.presentation.UiState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.autovoice.app.theme.AutoVoiceColors
import com.autovoice.app.ui.CHAT_MODE_HINT
import com.autovoice.app.ui.GuideReader
import com.autovoice.app.ui.ReplyBody
import com.autovoice.app.ui.VoiceWaveIndicator
import com.autovoice.app.ui.XiaomaiAvatar
import kotlinx.coroutines.delay

@Composable
internal fun AssistantScreen(
    state: UiState,
    error: String?,
    close: () -> Unit,
    onFinish: () -> Unit,
    onContinue: () -> Unit,
    navigation: (@Composable (com.autovoice.business.navigation.NavigationPanel) -> Unit)? = null,
) {
    val displayedError = error ?: state.chatError
    if (state.travelGuide.visible && displayedError == null) {
        GuideReader(state.travelGuide, close)
        return
    }
    val phase = windowPhase(state, error)
    LaunchedEffect(phase, state.admittedTurn, state.documentComplete, state.navigationPanel) {
        delay(phase.timeout ?: return@LaunchedEffect)
        close()
    }

    val phaseAccent = phase.accentColor()
    val isLiveVoice = phase in listOf(WindowPhase.INPUT, WindowPhase.LISTEN, WindowPhase.SPEAK, WindowPhase.FOLLOW_UP)
    val isThinking = phase in listOf(WindowPhase.THINK, WindowPhase.EXECUTE, WindowPhase.INIT)
    val cardShape = RoundedCornerShape(28.dp)
    val cardBrush = Brush.verticalGradient(
        colors = listOf(Color(0xFA142630), Color(0xFA0B161D)),
    )
    val borderColor = when (phase) {
        WindowPhase.ERROR -> AutoVoiceColors.StatusError.copy(alpha = 0.55f)
        WindowPhase.INPUT, WindowPhase.LISTEN, WindowPhase.SPEAK, WindowPhase.FOLLOW_UP ->
            phaseAccent.copy(alpha = 0.45f)
        WindowPhase.THINK, WindowPhase.EXECUTE ->
            phaseAccent.copy(alpha = 0.35f)
        else -> Color(0x2A8EC7BC)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .padding(horizontal = 14.dp, vertical = 16.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = close,
                ),
        )

        Column(
            modifier = Modifier
                .widthIn(max = 460.dp)
                .fillMaxWidth()
                .clip(cardShape)
                .background(cardBrush)
                .border(1.dp, borderColor, cardShape)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Top glowing handle accent
            Box(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .width(38.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(phaseAccent.copy(alpha = if (isLiveVoice || isThinking) 0.75f else 0.28f)),
            )

            // Header: Avatar + Name & Phase + Live Wave + Close
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                XiaomaiAvatar(
                    size = 40.dp,
                    active = isLiveVoice || isThinking,
                    accentColor = phaseAccent,
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = if (state.chatMode) "闲聊模式" else "小麦",
                            color = Color(0xFFF3FAF8),
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp,
                        )
                        Surface(
                            shape = CircleShape,
                            color = phaseAccent.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, phaseAccent.copy(alpha = 0.30f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(phaseAccent),
                                )
                                Text(
                                    text = phase.label,
                                    color = phaseAccent,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                    if (isLiveVoice || isThinking) {
                        VoiceWaveIndicator(
                            active = isLiveVoice,
                            thinking = isThinking,
                            color = phaseAccent,
                            modifier = Modifier.size(width = 28.dp, height = 12.dp),
                        )
                    }
                }
                TextButton(
                    onClick = close,
                    shape = CircleShape,
                    colors = ButtonDefaults.textButtonColors(
                        containerColor = Color(0x16FFFFFF),
                        contentColor = Color(0xFFC5D7D9),
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text("关闭", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }
            }

            if (state.chatMode) {
                Text(if (state.chatReady) CHAT_MODE_HINT else "连接后请再说一次。", color = Color(0xFFC5D7D9), fontSize = 13.sp, lineHeight = 18.sp)
            }
            HorizontalDivider(color = Color(0x18FFFFFF))

            // Scrollable dialogue body
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                state.lastRecognizedText?.takeIf { it.isNotBlank() }?.let { recognized ->
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0x14FFFFFF),
                        border = BorderStroke(1.dp, Color(0x1AFFFFFF)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = "你说",
                                color = Color(0xFF8FB5B8),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = recognized,
                                color = Color(0xFFE4F0EE),
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                            )
                        }
                    }
                }

                if (state.navigationPanel != null && navigation != null && displayedError == null) {
                    navigation(state.navigationPanel)
                } else if (displayedError != null) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0x26EF4444),
                        border = BorderStroke(1.dp, Color(0x55EF4444)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Box(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                            if (state.chatError != null) {
                                Text(displayedError, color = Color(0xFFFEE2E2), fontSize = 14.sp, lineHeight = 20.sp)
                            } else ReplyBody(
                                text = displayedError,
                                turn = null,
                                complete = true,
                                claim = state.overlayRevealClaim,
                                color = Color(0xFFFEE2E2),
                            )
                        }
                    }
                } else {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 2.dp)) {
                        ReplyBody(
                            text = when (phase) {
                                WindowPhase.CHOOSE -> "去哪个？可以直接说序号"
                                WindowPhase.CONNECTING -> "请稍候"
                                WindowPhase.CHAT_LISTEN -> state.lastReplyText ?: "我在听，请说"
                                WindowPhase.LISTEN -> "我在听，请说"
                                WindowPhase.INPUT -> "正在聆听…"
                                else -> state.lastReplyText ?: phase.label
                            },
                            turn = state.documentTurn.takeIf {
                                phase !in listOf(WindowPhase.CHOOSE, WindowPhase.LISTEN, WindowPhase.INPUT)
                            },
                            complete = state.documentComplete,
                            claim = state.overlayRevealClaim,
                            color = Color(0xFFF4FAF8),
                        )
                    }
                }
            }

            // Bottom tactile action bar
            val showFinish = state.recording
            val showContinue = !showFinish && displayedError == null && state.engineReady &&
                phase in listOf(WindowPhase.DONE, WindowPhase.SPEAK, WindowPhase.FOLLOW_UP)

            if (!state.chatMode && (showFinish || showContinue)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showFinish) {
                        Button(
                            onClick = onFinish,
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AutoVoiceColors.XiaomaiMint,
                                contentColor = AutoVoiceColors.XiaomaiInk,
                            ),
                            contentPadding = PaddingValues(horizontal = 22.dp, vertical = 10.dp),
                        ) {
                            Text("说完了", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        }
                    } else if (showContinue) {
                        OutlinedButton(
                            onClick = onContinue,
                            shape = CircleShape,
                            border = BorderStroke(1.dp, AutoVoiceColors.XiaomaiMint.copy(alpha = 0.5f)),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = AutoVoiceColors.XiaomaiMint.copy(alpha = 0.14f),
                                contentColor = AutoVoiceColors.XiaomaiMint,
                            ),
                            contentPadding = PaddingValues(horizontal = 22.dp, vertical = 10.dp),
                        ) {
                            Text("继续说", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        }
                    }
                }
            }
        }
    }
}

private fun WindowPhase.accentColor(): Color = when (this) {
    WindowPhase.CHAT_LISTEN, WindowPhase.INPUT, WindowPhase.LISTEN, WindowPhase.FOLLOW_UP -> AutoVoiceColors.StatusListening
    WindowPhase.SPEAK, WindowPhase.CHOOSE -> AutoVoiceColors.XiaomaiMint
    WindowPhase.CONNECTING, WindowPhase.THINK, WindowPhase.EXECUTE, WindowPhase.INIT -> AutoVoiceColors.StatusThinking
    WindowPhase.ERROR -> AutoVoiceColors.StatusError
    WindowPhase.DONE, WindowPhase.EXPIRED -> AutoVoiceColors.XiaomaiMintMuted
}
