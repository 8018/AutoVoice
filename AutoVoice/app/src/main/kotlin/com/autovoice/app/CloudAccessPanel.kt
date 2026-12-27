package com.autovoice.app

import com.autovoice.app.presentation.DemoMode
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
internal fun CloudAccessPanel(access: CloudAccess, settings: Boolean) {
    val state by access.status.collectAsState()
    if (state.message.isBlank() && (!settings || access.active == null)) return
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("云服务", style = MaterialTheme.typography.titleMedium)
            if (state.message.isNotBlank()) Text(state.message)
            if (state.input) {
                var code by remember { mutableStateOf("") }
                Text("在线时，语音和文字将发往云端处理。重装、清除数据或换机后需要重新邀请。")
                OutlinedTextField(
                    value = code, onValueChange = { if (it.length <= 128) code = it },
                    singleLine = true, label = { Text("一次性邀请码") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                Row {
                    Button(onClick = { access.activate(code) }, enabled = code.isNotBlank()) { Text("激活并联网") }
                    TextButton(onClick = { access.select(DemoMode.DEMO_OFFLINE) }) { Text("继续离线") }
                }
            }
            if (settings && access.active != null) {
                Text("本次在线期间可选。关闭将停止上传并清空待传数据。")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("分享诊断数据（设备信息、转写和响应记录）", Modifier.weight(1f))
                    Switch(state.diagnostic, { access.consent(it, false) })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("附加语音录音用于排查识别问题", Modifier.weight(1f))
                    Switch(state.audio, { access.consent(true, it) }, enabled = state.diagnostic)
                }
            }
            if (access.active != null || state.busy) {
                TextButton(onClick = { access.select(DemoMode.DEMO_OFFLINE) }, enabled = !state.busy) {
                    Text("切换离线")
                }
            }
        }
    }
}
