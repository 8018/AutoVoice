package com.autovoice.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.autovoice.app.ui.GuideReader
import com.autovoice.app.ui.ReplyBody
import kotlinx.coroutines.delay

@Composable
internal fun AssistantScreen(
    state: UiState,
    error: String?,
    close: () -> Unit,
    onFinish: () -> Unit,
    onContinue: () -> Unit,
    navigation: (@Composable (com.autovoice.app.navigation.NavigationPanel) -> Unit)? = null,
) {
    if (state.travelGuide.visible && error == null) {
        GuideReader(state.travelGuide, close)
        return
    }
    val phase = windowPhase(state, error)
    LaunchedEffect(phase, state.admittedTurn, state.documentComplete, state.navigationPanel) {
        delay(phase.timeout ?: return@LaunchedEffect)
        close()
    }
    Box(Modifier.fillMaxSize().systemBarsPadding().padding(16.dp), contentAlignment = Alignment.BottomStart) {
        Box(Modifier.matchParentSize().clickable(onClick = close))
        Column(Modifier.widthIn(max = 440.dp).fillMaxWidth()
            .background(Color(0xfa14222b), RoundedCornerShape(26.dp)).padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("小麦  ·  " + phase.label, Modifier.weight(1f), color = MaterialTheme.colorScheme.primary)
                TextButton(onClick = close) { Text("关闭") }
            }
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.lastRecognizedText?.takeIf { it.isNotBlank() }?.let { Text(it, color = Color.LightGray) }
                if (state.navigationPanel != null && navigation != null && error == null) {
                    navigation(state.navigationPanel)
                } else ReplyBody(error ?: when (phase) {
                    WindowPhase.CHOOSE -> "去哪个？可以直接说序号"
                    WindowPhase.LISTEN -> "我在听，请说"
                    WindowPhase.INPUT -> "正在聆听…"
                    else -> state.lastReplyText ?: phase.label
                }, state.documentTurn.takeIf { error == null && phase !in listOf(WindowPhase.CHOOSE,
                    WindowPhase.LISTEN, WindowPhase.INPUT) }, state.documentComplete, state.overlayRevealClaim, Color.White)
                if (state.recording) TextButton(onClick = onFinish) { Text("说完了") }
                else if (error == null && state.engineReady && phase in listOf(WindowPhase.DONE, WindowPhase.SPEAK, WindowPhase.FOLLOW_UP)) {
                    TextButton(onClick = onContinue) { Text("继续说") }
                }
            }
        }
    }
}
