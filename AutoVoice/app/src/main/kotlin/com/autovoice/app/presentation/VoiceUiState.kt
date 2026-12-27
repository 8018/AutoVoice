package com.autovoice.app.presentation

import com.autovoice.app.health.CapabilitySummary
import com.autovoice.business.TravelGuideSnapshot
import com.autovoice.business.navigation.*
import com.autovoice.dm.dialog.DialogueState
import com.autovoice.voicecore.health.ComponentHealthSnapshot
import com.autovoice.voiceengine.api.MONO_INPUT_ZONE

/** 功能模式。在线环境由构建类型固定：debug → dev，release → production。 */
enum class DemoMode(val label: String) {
    DEMO_FULL("在线"),
    DEMO_OFFLINE("离线"),
}

/** 车辆状态快照（StateFlow 携带不可变快照，避免直接暴露可变执行器）。 */
data class VehicleUiState(
    val acOn: Boolean = false,
    val acTemperature: Double = 24.0,
    val windowsOpen: Boolean = false,
    val climate: com.autovoice.business.climate.ClimateState = com.autovoice.business.climate.ClimateState(),
)

/** Pure presentation projection of [DialogueState]; it never drives dialogue transitions. */
enum class VoiceUiPhase { IDLE, LISTENING, UNDERSTANDING, EXECUTING, SPEAKING }

enum class FollowUpPhase { NONE, LISTENING, ENDED }

data class SavedPlacesUiState(
    val addresses: Map<SavedPlaceKind, SavedNavigationPlace> = emptyMap(),
    val edit: SavedPlaceEdit? = null,
    val message: String? = null,
    val resolving: Boolean = false,
    val readFailed: Boolean = false,
)

internal fun UiState.routeSummaries(panel: NavigationPanel): Map<String, String> {
    if (navigationPanel !== panel || panel.step != com.autovoice.navigation.Step.ROUTES) return emptyMap()
    val plan = panel.target ?: return emptyMap()
    return buildMap {
        for ((id, _) in panel.options) embedded.routeSummaries[plan to id]?.let { put(id, it) }
    }
}

/**
 * UI 状态（单一 StateFlow 来源）。
 *
 * - [sessionState]：单一对话状态机快照的 UI 投影，不是独立的状态源；
 * - [vehicle]：模拟车控面板快照；
 * - [mode] / [weakNetwork]：设置区纯 UI 状态；
 * - [recording]：按住录音中（按钮视觉，Task 50）；
 * - [vadUnavailable]：Silero VAD 模型加载失败（云端路段切分不可用，仅提示不阻断，Task 44）；
 * - [lastRecognizedText]：最近一次识别文本（Task 34）；[lastReplyText]：最近一次回复播报
 *   文本（Task 53：仲裁结果不再上屏，logcat 打印，界面留给识别/回复对话区）。
 */
data class UiState(
    val savedPlaces: SavedPlacesUiState = SavedPlacesUiState(),
    val locationHint: String? = null,
    val embedded: NavigationMapState = NavigationMapState(),
    val navigationPanel: NavigationPanel? = null,
    val sessionState: VoiceUiPhase = VoiceUiPhase.IDLE,
    val followUp: FollowUpPhase = FollowUpPhase.NONE,
    val vehicle: VehicleUiState = VehicleUiState(),
    val mode: DemoMode = DemoMode.DEMO_OFFLINE,
    val weakNetwork: Boolean = false,
    val permissionHint: Boolean = false,
    /** 按住录音中（Task 50 按钮模式；按钮视觉状态）。 */
    val recording: Boolean = false,
    val speechDetected: Boolean = false,
    /** Silero VAD 加载失败（云端路段切分不可用，仅提示不阻断）。 */
    val vadUnavailable: Boolean = false,
    /** Presentation-only indication that the selected audio frontend cannot run yet. */
    val speechFrontendUnavailable: Boolean = false,
    /** 最近一次本地 ASR 识别文本（Task 34 接线后可见识别结果，null = 尚未识别）。 */
    val lastRecognizedText: String? = null,
    /** 最近一次回复播报文本（Task 53：云端 AudioReply.speakText 或本地文本播报）。 */
    val lastReplyText: String? = null,
    val admittedTurn: String? = null,
    val documentTurn: String? = null,
    val documentComplete: Boolean = true,
    val revealClaim: java.util.concurrent.atomic.AtomicBoolean? = null,
    val overlayRevealClaim: java.util.concurrent.atomic.AtomicBoolean? = null,
    /**
     * 最近一次竞速胜出方（Task 61：UI 标志「端侧胜出 / 云端胜出」；端侧仲裁决策
     * arbiter=on-device 时按 route 更新，null = 尚无结果）。
     */
    val lastWinner: String? = null,
    /**
     * B5：云端 LLM 处理中占位（协议 §4.8）——收到 pending 帧 → true，最终语义到达 /
     * 新一轮开始 → false。仅 UI 状态（Header 显示"处理中…"徽标），无执行无播报。
     */
    val cloudPending: Boolean = false,
    /** 待机唤醒观察者已启用；底层与语音链共享同一个 AudioRecord。 */
    val wakeListening: Boolean = false,
    /** 设备采集会话已启用 AEC，播报期可用普通话术直接打断。 */
    val openMicBargeInAvailable: Boolean = false,
    /** 唤醒初始化/资源错误；null 表示无错误。 */
    val wakeError: String? = null,
    /** 导航 POI 候选；非空时在本应用内显示语音选择弹窗，尚未拉起地图。 */
    /** 已进入 S2S 闲聊锁域；麦克风常开且绕过端侧 ASR/NLU。 */
    val chatMode: Boolean = false,
    val chatReady: Boolean = false,
    val chatError: String? = null,
    /** 模拟音区 DOA（1=主驾，2=副驾，3=左后，4=右后）。 */
    val simulatedDoa: Int = MONO_INPUT_ZONE,
    val textInputError: String? = null,
    val travelGuide: TravelGuideSnapshot = TravelGuideSnapshot(),
    val componentHealth: ComponentHealthSnapshot = ComponentHealthSnapshot(),
    val capabilities: CapabilitySummary = CapabilitySummary(),
    val assemblyReady: Boolean = true,
    val engineReady: Boolean = false,
)
