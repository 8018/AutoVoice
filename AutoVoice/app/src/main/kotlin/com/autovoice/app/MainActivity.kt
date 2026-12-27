package com.autovoice.app

import com.autovoice.app.presentation.routeSummaries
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
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.autovoice.app.ui.AssistantSetupPanel
import com.autovoice.app.ui.AssistantSetupState
import com.autovoice.app.ui.SetupAction
import com.autovoice.app.ui.VoiceScreen

/** Assistant setup and the existing in-app voice console share the service-owned session. */
class MainActivity : ComponentActivity() {

    internal var runtime by mutableStateOf<VoiceRuntimeService?>(null)
        private set
    private var active by mutableStateOf(false)
    private var amapConfigured by mutableStateOf(false)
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
        amapConfigured = com.autovoice.app.navigation.AmapExitService.configured(this)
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
            com.autovoice.app.ui.AutoVoiceTheme(appDisplayOptions) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    androidx.activity.compose.BackHandler(enabled = state.chatMode) { viewModel.endAssistantInput() }
                    if (state.embedded.showMap) {
                        com.autovoice.app.ui.EmbeddedNavigationMap(state.embedded, viewModel.navigationRuntime)
                    } else VoiceScreen(
                        navigationPanel = {
                            state.navigationPanel?.let { panel ->
                                com.autovoice.app.ui.NavigationQuestion(
                                    panel, state.routeSummaries(panel), viewModel::navigationDrawn,
                                    viewModel::navigationClick, viewModel::saveNavigationCandidate,
                                )
                            }
                            com.autovoice.app.ui.NavigationRuntimePanel(
                                state.embedded, viewModel.navigationRuntime, viewModel::editRoute, viewModel::editExternalRoute,
                            )
                        },
                        systemAssistant = active,
                        assistant = {
                            AssistantSetupPanel(
                                state = AssistantSetupState(
                                    micGranted = micGranted, active = active, enabled = enabled,
                                    wakeListening = state.wakeListening, message = message,
                                    engineReady = state.engineReady, chatMode = state.chatMode,
                                    recording = state.recording && (!state.chatMode || state.chatReady),
                                    canExitAmap = canExitAmap, amapConfigured = amapConfigured, pauseReason = pauseReason,
                                    permissionsExpanded = setup,
                                    showFileAccess = setup && Build.VERSION.SDK_INT >= 30 &&
                                        !Environment.isExternalStorageManager(),
                                ),
                            ) { action ->
                                when (action) {
                                    SetupAction.EXIT_CHAT -> viewModel.endAssistantInput()
                                    SetupAction.MIC -> permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                                    SetupAction.ASSISTANT -> requestAssistant()
                                    SetupAction.ENABLE_WAKE -> enableWake()
                                    SetupAction.STOP_WAKE -> service.stopMonitoring()
                                    SetupAction.POWER -> showBackgroundSettings()
                                    SetupAction.TRY_WINDOW -> if (!AssistantService.tryWindow()) hint("系统助手尚未就绪")
                                    SetupAction.START_INPUT -> if (!viewModel.startAssistantInput()) hint("请检查麦克风和语音引擎")
                                    SetupAction.FINISH_INPUT -> viewModel.finishManualInput()
                                    SetupAction.TOGGLE_PERMISSIONS -> setup = !setup
                                    SetupAction.ACCESSIBILITY -> runCatching {
                                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                    }.onFailure { hint("请打开系统无障碍设置") }
                                    SetupAction.LOCATION -> permissionLauncher.launch(
                                        arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION),
                                    )
                                    SetupAction.FILES -> if (Build.VERSION.SDK_INT >= 30) requestAllFilesAccess()
                                }
                            }
                        },
                        state = state,
                        onModeChange = viewModel::setMode,
                        cloudSettings = { settings ->
                            viewModel.cloudAccess?.let { CloudAccessPanel(it, settings) }
                        },
                        onSelectDoa = viewModel::selectSimulatedDoa,
                        onWeakNetworkChange = viewModel::setWeakNetwork,
                        onSubmitText = viewModel::submitText,
                        onClimate = viewModel::controlClimate,
                        onSaveCurrentNavigationPlace = viewModel::saveCurrentNavigationPlace,
                        onDeleteSavedNavigationPlace = viewModel::deleteSavedNavigationPlace,
                        onConfirmSavedNavigationPlace = viewModel::confirmSavedNavigationPlace,
                        onCancelSavedNavigationPlace = viewModel::cancelSavedNavigationPlace,
                        onRefreshSavedPlaces = viewModel::refreshSavedPlaces,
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

internal val appDisplayOptions = com.autovoice.app.ui.DisplayOptions(
    avatar = R.drawable.xiaomai,
    longTextReveal = BuildConfig.LONG_TEXT_REVEAL,
)
