package com.autovoice.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import android.app.role.RoleManager
import android.widget.Toast
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.material3.Text
import androidx.compose.material3.Button
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.autovoice.app.ui.VoiceScreen

/** Assistant setup and the existing in-app voice console share the service-owned session. */
class MainActivity : ComponentActivity() {

    internal var runtime by mutableStateOf<VoiceRuntimeService?>(null)
        private set
    private var active by mutableStateOf(false)
    private var micGranted by mutableStateOf(false)
    private var visible = false
    private val binding = RuntimeBinding {
        runtime = it
        if (visible) it?.setPage(!active)
    }
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) enableWake() else hint("后台唤醒需要可见通知")
    }
    private fun hint(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private fun showBackgroundSettings() {
        val app = Uri.parse("package:$packageName")
        runCatching { startActivity(Intent("android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL", app)) }
            .recoverCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)) }
            .onFailure { hint("请在系统设置中查看小麦的耗电管理") }
    }

    private fun enableWake() {
        if (!isAssistant() || !canListen()) return hint("请先设置为默认助手并允许录音")
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        runCatching { startForegroundService(Intent(this, VoiceRuntimeService::class.java).setAction(VoiceRuntimeService.START)) }
            .onFailure { hint("系统未允许后台监听") }
    }

    private val roleRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        active = isAssistant()
        if (visible) runtime?.setPage(!active)
        if (!active) hint("未启用系统助手，可在系统默认应用设置中选择小麦")
    }

    private fun requestAssistant() {
        if (!active && Build.VERSION.SDK_INT >= 29) {
            val roles = getSystemService(RoleManager::class.java)!!
            if (roles.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && !roles.isRoleHeld(RoleManager.ROLE_ASSISTANT) &&
                runCatching { roleRequest.launch(roles.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)) }.isSuccess) return
        }
        runCatching { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
            .recoverCatching { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
            .onFailure { hint("此设备未提供默认助手设置") }
    }

    override fun onResume() {
        super.onResume()
        visible = true
        micGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        active = isAssistant()
        runtime?.setPage(!active)
    }

    override fun onStop() {
        visible = false
        runtime?.setPage(false)
        super.onStop()
    }

    override fun onDestroy() {
        binding.release(this)
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding.bind(this)
        // TTS 使用导航语音属性并映射到媒体流；显式指定后，物理音量键始终调整
        // 当前播报音量。AEC 由录音侧 VOICE_COMMUNICATION + AcousticEchoCanceler 提供。
        volumeControlStream = AudioManager.STREAM_MUSIC
        setContent {
            val service = runtime ?: return@setContent
            val viewModel = service.model
            val enabled by service.monitoring.collectAsState()
            val pauseReason by service.pauseReason.collectAsState()
            val message by service.message.collectAsState()
            val canExitAmap by com.autovoice.app.navigation.AmapExitService.enabled.collectAsState()
            val state by viewModel.uiState.collectAsState()

            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions(),
            ) {
                micGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (micGranted) {
                    service.setPage(visible && !active)
                } else {
                    viewModel.onPermissionDenied()
                }
            }

            var setup by rememberSaveable { mutableStateOf(false) }

            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    if (state.embedded.showMap) {
                        com.autovoice.app.ui.EmbeddedNavigationMap(state.embedded, viewModel.navigationRuntime)
                    } else VoiceScreen(
                        navigationPanel = {
                            state.navigationPanel?.let { com.autovoice.app.ui.NavigationQuestion(it, viewModel) }
                            com.autovoice.app.ui.NavigationRuntimePanel(state.embedded, viewModel.navigationRuntime)
                        },
                        systemAssistant = active,
                        assistant = {
                            if (!micGranted) {
                                Button(onClick = { permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO)) }) {
                                    Text("允许麦克风访问")
                                }
                            }
                            Button(onClick = ::requestAssistant) {
                                Text(if (active) "已设为默认助手 · 管理" else "设为默认语音助手")
                            }
                            if (active) {
                                Text(when {
                                    !enabled -> "后台唤醒关闭，仍可使用系统助手入口"
                                    pauseReason != null -> "监听已暂停，$pauseReason"
                                    state.wakeListening -> "正在监听「小麦小麦」或「你好麦麦」"
                                    else -> "正在启动唤醒"
                                })
                                Text("锁屏时暂停使用麦克风，解锁后自动恢复。可从通知停止。")
                                Button(onClick = { if (enabled) service.stopMonitoring() else enableWake() }) {
                                    Text(if (enabled) "停止后台唤醒" else "开启后台唤醒")
                                }
                                if (message.isNotBlank()) Text(message)
                                if (enabled) {
                                    Text("解锁后仍显示暂停？可在通知中恢复监听，或检查系统是否限制了后台运行。")
                                    TextButton(onClick = ::showBackgroundSettings) { Text("查看应用耗电管理") }
                                }
                                Button(enabled = micGranted, onClick = { if (!AssistantService.tryWindow()) hint("系统助手尚未就绪") }) { Text("试说一句") }
                            } else if (micGranted) {
                                Text("应用内语音仅在本页可见时启用")
                                Button(enabled = state.engineReady, onClick = {
                                    if (state.recording) viewModel.finishManualInput()
                                    else if (!viewModel.startAssistantInput()) hint("请检查麦克风和语音引擎")
                                }) { Text(if (state.recording) "说完了" else "应用内试说") }
                            }
                            TextButton(onClick = {
                                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                                    .onFailure { hint("请打开系统无障碍设置") }
                            }) {
                                Text(if (canExitAmap) "高德导航退出已启用 · 管理" else "开启外部高德导航退出")
                            }
                            if (!canExitAmap) Text("在无障碍设置中选择「小麦 · 高德导航退出」。仅在收到结束导航指令时操作高德退出按钮，不保存界面内容。")
                            TextButton(onClick = { setup = !setup }) { Text("导航定位与离线资源权限") }
                            if (setup) {
                                TextButton(onClick = {
                                    permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
                                }) { Text("允许导航定位") }
                                if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
                                    TextButton(onClick = ::requestAllFilesAccess) { Text("管理讯飞离线资源文件访问") }
                                }
                            }
                        },
                        state = state,
                        onModeChange = viewModel::setMode,
                        onSelectDoa = viewModel::selectSimulatedDoa,
                        onWeakNetworkChange = viewModel::setWeakNetwork,
                        onSubmitText = viewModel::submitText,
                        onClimate = viewModel::controlClimate,
                        onSelectDraftStop = viewModel::selectNavigationDraftStop,
                        onConfirmDraft = viewModel::confirmNavigationDraft,
                        onDismissDraft = viewModel::dismissNavigationDraft,
                        onSaveNavigationCandidate = viewModel::saveNavigationCandidate,
                        onSaveCurrentNavigationPlace = viewModel::saveCurrentNavigationPlace,
                        onDeleteSavedNavigationPlace = viewModel::deleteSavedNavigationPlace,
                        onConfirmSavedNavigationPlace = viewModel::confirmSavedNavigationPlace,
                        onCancelSavedNavigationPlace = viewModel::cancelSavedNavigationPlace,
                        onRefreshSavedPlaces = viewModel::refreshSavedPlaces,
                        onPreviewRoute = viewModel::previewCurrentRoute,
                        onDismissNavigationCandidates = viewModel::dismissNavigationCandidates,
                        onCandidatesDrawn = viewModel::candidatesDrawn,
                        onSelectNavigationCandidate = viewModel::selectNavigationCandidate,
                        onDismissTravelGuide = viewModel::dismissTravelGuide,
                    )
                }
            }
        }
    }

    /** 跳「所有文件访问」设置页；部分 ROM（荣耀 MagicOS）解析不了专用 action，兜底到应用详情页。 */
    @androidx.annotation.RequiresApi(30)
    private fun requestAllFilesAccess() {
        val settingsIntent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        startActivity(
            if (settingsIntent.resolveActivity(packageManager) != null) {
                settingsIntent
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            },
        )
    }
}
