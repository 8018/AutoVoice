package com.autovoice.app

import com.autovoice.voicebusiness.navigation.*
import com.autovoice.voicebusiness.dialog.TaskIdentity
import com.autovoice.app.navigation.*
import com.autovoice.gatewayclient.NavigationRouteCoordinate
import com.autovoice.gatewayclient.NavigationRoutePreviewTimeout
import com.autovoice.business.ActionExecutionGateway
import java.util.UUID
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException

import com.autovoice.voicebusiness.dialog.microphoneRoute
import com.autovoice.voiceengine.android.loadEngineConfiguration
import com.autovoice.voiceengine.api.CaptureState
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.autovoice.business.vehicle.MockVehicleState
import com.autovoice.business.TravelGuideSnapshot
import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.content.Context
import android.content.Intent as AndroidIntent
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.autovoice.app.BuildConfig
import com.autovoice.app.health.*
import com.autovoice.voicebusiness.dialog.DialogueSnapshot
import com.autovoice.voicebusiness.dialog.DialogueState
import com.autovoice.voicebusiness.navigation.AppDialogueManager
import com.autovoice.voicebusiness.navigation.NavigationExecutor
import com.autovoice.voicebusiness.navigation.NavigationSnapshot
import com.autovoice.voicebusiness.navigation.NavigationOperation as TripOperation
import com.autovoice.voicecore.DemoConfig
import com.autovoice.voicecore.DecisionEntry
import com.autovoice.voicecore.health.*
import com.autovoice.voiceengine.api.CaptureEvent
import com.autovoice.voiceengine.api.MONO_INPUT_ZONE
import com.autovoice.voiceengine.api.RecognitionEvent
import com.autovoice.voiceengine.api.EngineLifecycle
import com.autovoice.voiceengine.api.Registration
import com.autovoice.voiceengine.api.SUPPORTED_INPUT_ZONES
import com.autovoice.voiceengine.api.TextSubmission
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
) {
    companion object {
        fun from(state: MockVehicleState): VehicleUiState =
            VehicleUiState(
                acOn = state.isAcOn,
                acTemperature = state.acTemperature,
                windowsOpen = state.isWindowsOpen,
                climate = state.climateState,
            )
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

data class UiState(
    val savedPlaces: SavedPlacesUiState = SavedPlacesUiState(),
    val locationHint: String? = null,
    val embedded: com.autovoice.app.navigation.NavigationRuntimeUi = com.autovoice.app.navigation.NavigationRuntimeUi(sdkConfigured = BuildConfig.AMAP_ANDROID_KEY.isNotBlank()),
    val navigation: NavigationSnapshot = NavigationSnapshot(),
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
    /** 模拟音区 DOA（1=主驾，2=副驾，3=左后，4=右后）。 */
    val simulatedDoa: Int = MONO_INPUT_ZONE,
    val textInputError: String? = null,
    val travelGuide: TravelGuideSnapshot = TravelGuideSnapshot(),
    val componentHealth: ComponentHealthSnapshot = ComponentHealthSnapshot(),
    val capabilities: CapabilitySummary = CapabilitySummary(),
    val assemblyReady: Boolean = true,
    val engineReady: Boolean = false,
) {
    val navigationCandidates: List<NavigationExecutor.NavigationCandidate> get() = navigation.candidates
}

/** UI projection of the active application session and its engine generation. */
class MainViewModel internal constructor(
    application: Application,
    private val readConfiguration: (Context, String, String, String) -> DemoConfig,
) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, ::loadEngineConfiguration)

    private val healthRegistry = ProcessComponentHealth.registry
    private val modeLock = Mutex()
    private var reporting: ChannelComponentReporting? = null
    @Volatile private var session: AppVoiceSession? = null
    private var observations: Job? = null
    private var initializationListener: Registration? = null
    private var inputListener: Registration? = null
    private var capture = CaptureState()
    private var cloudRouteEnabled = false
    private var foreground = false
    @Volatile private var requestedMode: DemoMode? = null
    @Volatile private var generation = 0L
    private var cleared = false
    val vehicleState = MockVehicleState()

    fun controlClimate(actions: String) {
        vehicleState.controlClimate(actions) ?: return
        _uiState.update { it.copy(vehicle = VehicleUiState.from(vehicleState)) }
    }

    private var dismissGuide: (String) -> Unit = {}
    private val _uiState = MutableStateFlow(UiState(assemblyReady = false))
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()
    // An explicit dismissal is for the visible session only. Never replay it on the next wake.
    private val exits = MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 1)
    internal val dialogueExits = exits.asSharedFlow()
    private val vehicleContext = PhoneVehicleContextProvider(getApplication()) { hint ->
        _uiState.update { it.copy(locationHint = hint) }
    }
    private val savedPlaces = SavedNavigationPlaces(
        SavedNavigationPlaceStore(LocalSavedNavigationPlaceStorage {
            application.noBackupFilesDir.resolve("navigation-places")
        }),
        currentUserId = { "device-local" },
    )
    private val currentNavigationAddress = CurrentNavigationAddress(application)
    private val draftTurnGate = ActionExecutionGateway()
    private val savedPlaceCommands = SavedNavigationCommandRouter(::handleSavedNavigationCommand)
    private var addressResolution: Job? = null

    private val navigationControlTurnGate = ActionExecutionGateway()
    internal val navigationRuntime = com.autovoice.app.navigation.NavigationRuntime(
        getApplication(), BuildConfig.AMAP_ANDROID_KEY,
        position = { vehicleContext.routeOriginPosition()?.let {
            com.autovoice.voicebusiness.navigation.NavigationTarget("当前位置", it.latitude, it.longitude)
        } },
        refreshPosition = { vehicleContext.refresh(forSavedAddress = true) },
        publish = { state -> _uiState.update { it.copy(embedded = state) } },
        captureOperationRecorder = { session?.navigationRecorder() },
    )
    private val navigationInput: NavigationInputController? =
        if (!BuildConfig.DEBUG || !BuildConfig.NAVIGATION_PROPOSAL_TEST) null
        else NavigationInputController(
            publish = { panel -> _uiState.update { it.copy(navigationPanel = panel) } },
            savedPlace = savedPlaces::snapshot,
            dispatch = ::dispatchNavigation,
            activeTrip = navigationRuntime::activeTrip,
            stopNavigation = navigationRuntime::stopTrip,
            stopExternal = navigationRuntime::stopExternalFromVoice,
            exitDialogue = {
                session?.exitCurrentDialogue()
                exits.tryEmit(Unit)
            },
            editSaved = ::handleSavedNavigationCommand,
        )

    private val navigationDispatch by lazy {
        NavigationDispatch(
            checkNotNull(navigationInput), savedPlaces::snapshot, navigationRuntime::activeTrip,
            { navigationRuntime.embeddedAvailable }, navigationRuntime::convertGps,
            plan = { request ->
                kotlinx.coroutines.suspendCancellableCoroutine { pending ->
                    navigationRuntime.planTrip(request) { routes ->
                        if (pending.isActive) pending.resumeWith(Result.success(routes))
                    }
                }
            },
            query = { payload -> session?.navigationGateway?.navigationQuery(payload)?.payload },
            effects = NavigationEffects(navigationRuntime::dispatchStart),
            feedback = ::showDraftFeedback,
            audit = navigationRuntime.operations,
        )
    }

    private fun dispatchNavigation(operation: TripOperation) {
        viewModelScope.launch(Dispatchers.Main) { navigationDispatch.dispatch(operation) }
    }

    internal fun navigationDrawn(panel: NavigationPanel) {
        navigationInput?.presented(panel)
    }

    internal fun navigationClick(panel: NavigationPanel, target: String?) {
        showDraftFeedback(navigationInput?.click(panel, target)?.takeIf { it.isNotEmpty() })
    }

    private val dialogueManager = AppDialogueManager(
        savedPlace = savedPlaces::read,
        mapRequest = navigationRuntime::handleTrip,
        normalizeTrip = ::normalizeNavigationDraft,
        embeddedStop = navigationRuntime::stopFromVoice,
        interactionIdProvider = { turnId ->
            session?.snapshot?.value?.takeIf { it.turnId == turnId }?.interactionId
        },
        onNavigation = { snapshot -> _uiState.update { it.copy(navigation = snapshot) } },
        onReplyText = { text -> _uiState.update { it.copy(documentTurn = null, documentComplete = true, lastReplyText = text) } },
        launchNavigation = ::launchNavigation,
        applyChatMode = { enabled -> session?.setRealtimeInput(enabled, _uiState.value.simulatedDoa) == true },
    )

    private fun launchNavigation(uri: String): Boolean = runCatching {
        getApplication<Application>().startActivity(
            AndroidIntent(AndroidIntent.ACTION_VIEW, Uri.parse(uri))
                .addFlags(AndroidIntent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    }.getOrDefault(false)

    fun previewCurrentRoute() {
        val current = dialogueManager.navigationSession.snapshot
        current.trip?.let { navigationRuntime.previewTrip(it, current.destinationIsGps) }
    }

    fun selectNavigationDraftStop(revision: Long, candidateId: String) {
        showDraftFeedback(dialogueManager.selectDraftStop(revision, candidateId))
    }

    fun confirmNavigationDraft(revision: Long) {
        showDraftFeedback(dialogueManager.confirmDraft(revision))
    }

    fun dismissNavigationDraft(revision: Long) {
        showDraftFeedback(dialogueManager.dismissDraft(revision))
    }

    private fun normalizeNavigationDraft(request: NavigationNormalizationRequest) {
        // Always post so synchronous confirmation can finish publishing its pending feedback first.
        viewModelScope.launch(Dispatchers.Main) {
            val snapshot = dialogueManager.navigationSession.snapshot
            if (!snapshot.normalizingDraft || snapshot.draft?.revision != request.revision) return@launch

            val origin = vehicleContext.routeOriginPosition()?.let {
                NavigationRouteCoordinate(it.latitude, it.longitude, "WGS84")
            }
            val gateway = session?.navigationGateway
            val result = when {
                origin == null -> {
                    vehicleContext.refresh(forSavedAddress = true)
                    NavigationNormalizationResult.Failure.MISSING_LOCATION
                }
                gateway == null -> NavigationNormalizationResult.Failure.UNAVAILABLE
                else -> try {
                    withTimeoutOrNull(12_000L) {
                        val id = UUID.randomUUID().toString()
                        gateway.previewRoutes(id, origin, request.trip.destination.coordinate(),
                            request.trip.waypoints.map { it.coordinate() }, request.preference.name)
                            .normalizedTrip(id, request.trip)
                    }
                        ?: NavigationNormalizationResult.Failure.TIMEOUT
                } catch (_: NavigationRoutePreviewTimeout) {
                    NavigationNormalizationResult.Failure.TIMEOUT
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    NavigationNormalizationResult.Failure.UNAVAILABLE
                }
            }
            showDraftFeedback(dialogueManager.navigationExecutor.completeDraftNormalization(request.revision, result)?.userFeedback)
        }
    }

    private fun showDraftFeedback(message: String?) {
        message?.let { _uiState.update { state -> state.copy(documentTurn = null, documentComplete = true, lastReplyText = it) } }
    }

    private fun handleDraftCommand(turnId: String, text: String): String? {
        if (draftTurnGate.hasClaimed(turnId)) return ""
        val action = dialogueManager.draftCommand(text) ?: return null
        var message = ""
        val status = draftTurnGate.execute(turnId) {
            message = action().orEmpty()
            true
        }
        return when (status) {
            ActionExecutionGateway.Result.APPLIED -> message
            ActionExecutionGateway.Result.DUPLICATE -> ""
            else -> "行程草稿操作未完成，请重试"
        }
    }

    fun refreshSavedPlaces() {
        try {
            val addresses = SavedPlaceKind.entries.mapNotNull { kind ->
                savedPlaces.read(kind)?.let { kind to it }
            }.toMap()
            updateSavedPlaces { copy(addresses = addresses, readFailed = false) }
        } catch (_: SavedNavigationPlaceStore.StorageUnavailable) {
            updateSavedPlaces { copy(addresses = emptyMap(), readFailed = true) }
        }
    }

    fun saveCurrentNavigationPlace(kind: SavedPlaceKind) {
        clearSavedPlaceRequest()
        val position = vehicleContext.savedAddressPosition()
        if (position == null) {
            vehicleContext.refresh(forSavedAddress = true)
            showSavedPlaceProposal(kind, savedPlaces.prepareSave(kind, null))
            return
        }

        updateSavedPlaces { copy(resolving = true, message = null) }
        addressResolution = viewModelScope.launch {
            val place = withContext(Dispatchers.IO) { currentNavigationAddress.resolve(position) }
            if (place == null) {
                updateSavedPlaces { copy(resolving = false, message = "未能解析当前位置的地址，请稍后重试或从导航候选中选取") }
            } else {
                showSavedPlaceProposal(kind, savedPlaces.prepareSave(kind, place))
            }
        }
    }

    fun saveNavigationCandidate(
        rendered: NavigationSnapshot,
        candidate: NavigationExecutor.NavigationCandidate,
        kind: SavedPlaceKind,
    ) {
        if (session == null || candidate !in rendered.candidates) return
        val identity = TaskIdentity(
            rendered.interactionId ?: return,
            rendered.taskId ?: return,
            rendered.candidateVersion,
        )
        val selectionId = rendered.selectionId ?: return
        if (!dialogueManager.navigationSession.cancelSelection(selectionId, identity)) return
        rendered.originTurnId?.let { session?.dismissNavigation(identity.interactionId, it) }
        clearSavedPlaceRequest()
        val address = listOf(candidate.poiname, candidate.address)
            .filter(String::isNotBlank).distinct().joinToString(" · ")
        val target = NavigationTarget(address, candidate.lat, candidate.lon)
        showSavedPlaceProposal(kind, savedPlaces.prepareSave(kind, SavedNavigationPlace(target)))
    }

    fun deleteSavedNavigationPlace(kind: SavedPlaceKind) {
        clearSavedPlaceRequest()
        showSavedPlaceProposal(kind, savedPlaces.prepareDelete(kind))
    }

    fun confirmSavedNavigationPlace(edit: SavedPlaceEdit) {
        val message = when (savedPlaces.confirm(edit)) {
            SavedPlaceCommit.SAVED -> "已保存${edit.kind.label}"
            SavedPlaceCommit.DELETED -> "已删除${edit.kind.label}"
            SavedPlaceCommit.EXPIRED -> "这项确认已失效，请重新操作"
            SavedPlaceCommit.STORAGE_UNAVAILABLE -> "未能更新${edit.kind.label}，请稍后重试"
        }
        updateSavedPlaces { if (this.edit === edit) copy(edit = null, message = message) else this }
        refreshSavedPlaces()
    }

    fun cancelSavedNavigationPlace(edit: SavedPlaceEdit) {
        savedPlaces.cancel(edit)
        updateSavedPlaces { if (this.edit === edit) copy(edit = null) else this }
    }

    private fun clearSavedPlaceRequest() {
        addressResolution?.cancel()
        addressResolution = null
        _uiState.value.savedPlaces.edit?.let(savedPlaces::cancel)
        updateSavedPlaces { copy(edit = null, resolving = false, message = null) }
    }

    private fun showSavedPlaceProposal(kind: SavedPlaceKind, proposal: SavedPlaceProposal) {
        val edit = (proposal as? SavedPlaceProposal.Ready)?.edit
        val message = when (proposal) {
            is SavedPlaceProposal.Ready -> null
            SavedPlaceProposal.UNKNOWN_LOCATION -> "未取得近期精确定位，请稍后重试或从导航候选中选取"
            SavedPlaceProposal.UNSET -> "还没有设置${kind.label}"
            SavedPlaceProposal.STORAGE_UNAVAILABLE -> "暂时无法读取${kind.label}，请稍后重试"
        }
        updateSavedPlaces { copy(edit = edit, message = message, resolving = false) }
    }

    private fun updateSavedPlaces(update: SavedPlacesUiState.() -> SavedPlacesUiState) {
        _uiState.update { it.copy(savedPlaces = it.savedPlaces.update()) }
    }

    private fun handleSavedNavigationCommand(turnId: String, command: SavedPlaceCommand): String = when (command) {
        is SavedPlaceCommand.Navigate -> savedPlaces.navigate(command.kind, turnId, dialogueManager)
        is SavedPlaceCommand.UseCurrentLocation -> {
            dialogueManager.dismissSelection()
            viewModelScope.launch { saveCurrentNavigationPlace(command.kind) }
            "请查看屏幕上的当前位置解析结果"
        }
        is SavedPlaceCommand.Delete -> {
            dialogueManager.dismissSelection()
            viewModelScope.launch { deleteSavedNavigationPlace(command.kind) }
            "请查看屏幕上的${command.kind.label}删除提示"
        }
    }

    private fun handleRuntimeNavigationCommand(turnId: String, text: String): String? {
        if (navigationControlTurnGate.hasClaimed(turnId)) return ""
        val action = navigationRuntime.resolveVoiceCommand(text) ?: return null
        var message = ""
        navigationControlTurnGate.execute(turnId) { message = action(); true }
        return message
    }

    private fun localNavigation(turnId: String, text: String): String? =
        handleDraftCommand(turnId, text) ?: handleRuntimeNavigationCommand(turnId, text) ?:
            savedPlaceCommands.handle(turnId, text)

    fun dismissNavigationCandidates(displayed: NavigationSnapshot) =
        dialogueManager.dismissCandidates(displayed)

    fun candidatesDrawn(displayed: NavigationSnapshot) {
        displayed.originTurnId?.let { dialogueManager.navigationExecutor.recordStage(it, "candidates_drawn") }
    }

    fun selectNavigationCandidate(displayed: NavigationSnapshot, candidate: NavigationExecutor.NavigationCandidate) {
        displayed.originTurnId?.let { dialogueManager.navigationExecutor.recordStage(it, "candidate_tapped") }
        dialogueManager.selectCandidate(displayed, candidate)
    }

    private val shutdownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        if (navigationInput != null) navigationRuntime.enableUnifiedNavigation(::launchNavigation)
        refreshSavedPlaces()
        navigationRuntime.previewRoutes = { plan ->
            val gateway = checkNotNull(session?.navigationGateway)
            val response = gateway.previewRoutes(plan.id, plan.origin?.coordinate(gps = true),
                plan.trip.destination.coordinate(plan.destinationIsGps),
                plan.trip.waypoints.map { it.coordinate() }, plan.preference.name)
            require(response.operationId == plan.id)
            require(response.status in setOf("OK", "NO_ROUTE"))
            fun Long?.boundedInt() = this?.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()
            response.routes.map { MapRoute(it.id, it.distanceMeters.boundedInt(), it.durationSeconds.boundedInt(), it.tollYuan) }
        }
        viewModelScope.launch {
            healthRegistry.snapshot.collect { health ->
                _uiState.update { projectHealthAndCapture(it, health, capture) }
            }
        }
        setMode(restoreMode())
    }

    /** 单一投影入口：统一合并健康快照与采集快照，消除两路异步流互相覆写 vad/frontend/wakeError 的踩踏。 */
    private fun projectHealthAndCapture(
        current: UiState,
        health: ComponentHealthSnapshot,
        captureState: CaptureState,
    ): UiState {
        val wake = health.components["wake"]
        return current.copy(
            componentHealth = health,
            capabilities = capabilities(health, captureState),
            recording = captureState.recording,
            wakeListening = captureState.wakeListening,
            chatMode = captureState.chatMode,
            openMicBargeInAvailable = captureState.openMicBargeInAvailable,
            permissionHint = captureState.permissionRequired,
            vadUnavailable = captureState.vadUnavailable || health.components["vad"]?.lifecycle == Lifecycle.FAILED,
            speechFrontendUnavailable = captureState.frontendUnavailable || health.components["frontend"]?.lifecycle == Lifecycle.FAILED,
            wakeError = captureState.wakeError
                ?: wake?.error?.message
                ?: wake?.rootCauseId?.let { id -> health.components[id]?.error?.message },
        )
    }

    private fun capabilities(
        health: ComponentHealthSnapshot = healthRegistry.snapshot.value,
        captureState: CaptureState = capture,
    ) = CapabilityEvaluator.evaluate(health, _uiState.value.mode == DemoMode.DEMO_FULL,
        captureState.auxiliaryBridgeAvailable, captureState.localBridgeAvailable, cloudRouteEnabled,
        captureState.frontendUnavailable, captureState.openMicDeviceValidated)

    /** 切换模拟音区（主驾/副驾/左后/右后），重置当前轮并更新输入音区。 */
    fun selectSimulatedDoa(doa: Int) {
        if (doa !in SUPPORTED_INPUT_ZONES || doa == _uiState.value.simulatedDoa) return
        if (dialogueManager.isChatMode) setChatMode(false)
        dialogueManager.onDialogueReset()
        navigationInput?.reset()
        session?.selectSimulatedDoa(doa)
        _uiState.update { it.copy(simulatedDoa = doa, cloudPending = false) }
    }

    /** The button opens or finalizes an input turn. The foreground lifecycle owns the physical microphone. */
    fun startManualInput() {
        if (!_uiState.value.engineReady) return
        vehicleContext.refresh()
        session?.startManualInput(_uiState.value.simulatedDoa)
    }

    fun finishManualInput() { session?.finishManualInput() }

    internal var onKeyword: (() -> Unit)? = null

    internal fun startAssistantInput(): Boolean {
        if (!foreground || !_uiState.value.engineReady) return false
        if (session?.captureState?.value?.recording == true) return true
        return session?.startAssistantInput(_uiState.value.simulatedDoa) == true
    }

    internal fun endAssistantInput() {
        session?.cancelManualInput()
        if (dialogueManager.isChatMode) setChatMode(false)
        dialogueManager.onBackground()
        session?.exitCurrentDialogue()
        _uiState.update { it.copy(lastRecognizedText = null, documentTurn = null, documentComplete = true, lastReplyText = null, cloudPending = false,
            followUp = FollowUpPhase.NONE) }
    }

    internal fun dismissNews() = session?.dismissNews()

    internal fun dismissVisibleGuide() {
        val guide = uiState.value.travelGuide
        if (guide.visible) dismissTravelGuide(guide.turnId)
    }

    internal fun pauseGuideCapture() {
        vehicleContext.stopRefresh()
        session?.pauseGuideCapture()
    }

    fun submitText(text: String): Boolean {
        val current = session ?: return false
        if (_uiState.value.chatMode || _uiState.value.recording) {
            _uiState.update { it.copy(textInputError = "当前正在语音输入，请稍后再发送文字") }
            return false
        }
        if (navigationInput == null) localNavigation(UUID.randomUUID().toString(), text)?.let { response ->
            current.dismissNews()
            dismissVisibleGuide()
            _uiState.update { it.copy(admittedTurn = null, lastRecognizedText = text, documentTurn = null, documentComplete = true, lastReplyText = response, textInputError = null) }
            return true
        }
        val outcome = current.submitText(text)
        _uiState.update {
            it.copy(textInputError = when (outcome) {
                TextSubmission.ACCEPTED -> null
                TextSubmission.NO_ROUTE -> "当前模式不支持云端文字输入"
                TextSubmission.BUSY -> "文字输入暂不可用，请稍后重试"
                TextSubmission.DUPLICATE_REQUEST -> "请勿重复发送"
            })
        }
        return outcome == TextSubmission.ACCEPTED
    }

    fun onForeground() {
        foreground = true
        vehicleContext.refresh()
        val granted = getApplication<Application>().checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        session?.onForeground(granted)
    }

    fun onAudioPermissionGranted() {
        vehicleContext.refresh()
        session?.onAudioPermissionGranted(foreground)
    }

    fun onBackground() {
        foreground = false
        vehicleContext.stopRefresh()
        dialogueManager.onBackground()
        session?.onBackground()
    }

    fun onPermissionDenied() { session?.onPermissionDenied() }
    fun clearPermissionHint() = onAudioPermissionGranted()

    private fun handleDialogueState(snapshot: DialogueSnapshot) {
        dialogueManager.onInteractionChanged(snapshot.interactionId)
        val state = dialogueToUiPhase(snapshot.state)
        _uiState.update {
            val followUp = when {
                snapshot.state == DialogueState.LISTENING && snapshot.followUpOriginTurnId != null ->
                    FollowUpPhase.LISTENING
                state == VoiceUiPhase.IDLE && it.followUp != FollowUpPhase.NONE -> FollowUpPhase.ENDED
                else -> FollowUpPhase.NONE
            }
            it.copy(sessionState = state, followUp = followUp)
        }
    }

    private fun dialogueToUiPhase(state: DialogueState): VoiceUiPhase = when (state) {
        DialogueState.DORMANT -> VoiceUiPhase.IDLE
        DialogueState.LISTENING -> VoiceUiPhase.LISTENING
        DialogueState.PROCESSING -> VoiceUiPhase.UNDERSTANDING
        DialogueState.RESPONDING -> VoiceUiPhase.EXECUTING
        DialogueState.SPEAKING -> VoiceUiPhase.SPEAKING
    }

    private fun setChatMode(enabled: Boolean) {
        if (!dialogueManager.setChatMode(enabled)) return
        _uiState.update {
            it.copy(
                chatMode = enabled,
                sessionState = if (enabled) VoiceUiPhase.LISTENING else
                    dialogueToUiPhase(session?.snapshot?.value?.state ?: DialogueState.DORMANT),
            )
        }
    }

    fun setMode(mode: DemoMode) {
        if (requestedMode == mode && (_uiState.value.assemblyReady || session == null && modeLock.isLocked)) return
        requestedMode = mode
        viewModelScope.launch {
            modeLock.withLock {
                if (requestedMode != mode || cleared) return@withLock
                if (session != null && _uiState.value.mode == mode && _uiState.value.assemblyReady) return@withLock
                if (dialogueManager.isChatMode) setChatMode(false)
                session?.cancelManualInput()
                ++generation
                closeSession()
                dialogueManager.onModeChanged()
                capture = CaptureState()
                _uiState.update { it.copy(mode = mode, assemblyReady = false, engineReady = false, recording = false,
                    chatMode = false, wakeListening = false, openMicBargeInAvailable = false) }
                val channelId = BuildConfig.FLAVOR
                val health = ChannelComponentReporting(healthRegistry, channelId, healthRegistry.beginGeneration(channelId))
                reporting = health
                health.registerDefaults()
                val app = getApplication<Application>()
                val onlineAsset = BuildConfig.ONLINE_CONFIG_ASSET
                val asset = if (mode == DemoMode.DEMO_FULL) onlineAsset else ASSET_DEMO_OFFLINE
                val config = health.readConfig {
                    readConfiguration(app, asset, onlineAsset, BuildConfig.GATEWAY_AUTH_TOKEN)
                } ?: return@withLock
                cloudRouteEnabled = config.cloud.enabled
                if (!cloudRouteEnabled) health.disabled("cloud")
                health.preparePlayback()
                val owner = generation
                fun current() = generation == owner && requestedMode == mode
                fun updateUi(change: (UiState) -> UiState) {
                    _uiState.update { state -> if (current()) change(state) else state }
                }
                try {
                    val next = AppVoiceAssembly.create(
                        cfg = config, context = app, reporting = health,
                        sink = { if (current()) addDecision(it) },
                        vehicle = vehicleState, vehicleContext = vehicleContext,
                        dialogueManager = dialogueManager.takeIf { navigationInput == null },
                        navigationInput = navigationInput,
                        onVehicleApplied = { updateUi { it.copy(vehicle = VehicleUiState.from(vehicleState)) } },
                        // A live transcript for the new command can arrive before admission.
                        onCommandAdmitted = { turn -> updateUi { it.copy(admittedTurn = turn, documentTurn = null, documentComplete = true, lastReplyText = null, lastWinner = null) } },
                        localNavigation = { id, text -> if (current()) localNavigation(id, text) else null },
                        onLocalRecognized = { text -> updateUi { it.copy(lastRecognizedText = text) } },
                        onDocumentReply = { turn, text, done -> updateUi {
                            if (turn != it.admittedTurn || (it.documentTurn == turn && it.documentComplete && !done)) it
                            else it.copy(documentTurn = turn,
                                revealClaim = if (it.documentTurn == turn) it.revealClaim else java.util.concurrent.atomic.AtomicBoolean(),
                                lastReplyText = text, documentComplete = done)
                        } },
                        onReplyText = { text -> updateUi { it.copy(documentTurn = null, documentComplete = true, lastReplyText = text) } },
                        onCloudPending = { pending -> updateUi { it.copy(cloudPending = pending) } },
                        onConversationMode = { if (current()) setChatMode(it) },
                        onDialogueState = { if (current()) handleDialogueState(it) },
                        onDialogueExit = { if (current()) exits.tryEmit(Unit) },
                        onTextInputError = { error -> updateUi { it.copy(textInputError = error) } },
                        onGuideChanged = { guide -> updateUi { it.copy(travelGuide = guide) } },
                        bindGuideDismiss = { if (current()) dismissGuide = it },
                        onReset = {
                            if (current()) {
                                dialogueManager.onDialogueReset()
                                navigationInput?.reset()
                                session?.resetDialogue()
                            }
                        },
                        onFollowUpUnavailable = { window ->
                            if (current() && session?.snapshot?.value?.microphoneRoute() == window) {
                                dialogueManager.onInteractionExpired(window.interactionId)
                                session?.onInteractionExpired(window.interactionId)
                            }
                        },
                    )
                    session = next
                    if (!current() || cleared || requestedMode != mode) {
                        closeSession()
                        return@withLock
                    }
                    initializationListener = next.registerInitializationListener { snapshot ->
                        updateUi { it.copy(assemblyReady = snapshot.lifecycle == EngineLifecycle.INITIALIZED,
                            engineReady = snapshot.ready) }
                    }
                    inputListener = next.registerRecognitionListener { event ->
                        val wake = event.value as? RecognitionEvent.Wake
                        if (wake != null) viewModelScope.launch {
                            if (current() && foreground) {
                                _uiState.update { it.copy(lastRecognizedText = null, documentTurn = null, documentComplete = true, lastReplyText = null) }
                                if (wake.event.keyword.isNotBlank()) onKeyword?.invoke()
                            }
                        }
                        val input = event.value as? RecognitionEvent.Audio
                        if (input != null) viewModelScope.launch {
                            if (current() && foreground) {
                                val detected = input.event is CaptureEvent.Opened
                                _uiState.update { it.copy(speechDetected = detected) }
                                if (detected) vehicleContext.refresh()
                            }
                        }
                    }
                    observations = viewModelScope.launch {
                        launch { next.playbackSpeaking.collect(next::setPlaybackSpeaking) }
                        next.captureState.collect { state ->
                            if (current()) {
                                capture = state
                                val healthSnapshot = healthRegistry.snapshot.value
                                _uiState.update { projectHealthAndCapture(it, healthSnapshot, state) }
                            }
                        }
                    }
                    next.setInputZone(_uiState.value.simulatedDoa)
                    next.setWeakNetwork(_uiState.value.weakNetwork)
                    handleDialogueState(next.snapshot.value)
                    if (foreground) onForeground()
                    persistMode(mode)
                    updateUi { it.copy(capabilities = capabilities()) }
                } catch (failure: Throwable) {
                    ++generation
                    closeSession(releaseHealth = false)
                    _uiState.update { it.copy(assemblyReady = false, engineReady = false) }
                    failure.rethrowCancellationOrFatal()
                    val reporter = health.reporter("config")
                    reporter.report(reporter.start("create"), ComponentUpdate.failed(initializationError(failure, ErrorCode.CONFIG_INVALID)))
                }
            }
        }
    }

    fun setWeakNetwork(enabled: Boolean) {
        _uiState.update { it.copy(weakNetwork = enabled) }
        session?.setWeakNetwork(enabled)
    }

    // ------------------------------------------------------------------ Task 20 接线点

    /**
     * 仲裁器 sink：仲裁结果只打 logcat（Task 53：不再上屏，界面留给识别/回复）；
     * Task 61 补「胜出方」UI 标志：仅端侧仲裁决策（arbiter=on-device）映射 route
     * （local → 端侧 / cloud → 云端），云端决策（arbiter=cloud）与兜底不覆盖。
     * 日志格式对齐原 UI 行：HH:mm:ss.SSS · 仲裁 arbiter → route: reason。
     */
    internal fun addDecision(entry: DecisionEntry) {
        if (entry.arbiter == "on-device") {
            _uiState.update {
                it.copy(lastWinner = when (entry.route) {
                    "cloud" -> WINNER_CLOUD
                    else -> WINNER_LOCAL
                })
            }
        }
        val time = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
            .format(Instant.ofEpochMilli(entry.timestampMs)
                .atZone(ZoneId.systemDefault()).toLocalTime())
        Log.i(TAG, "仲裁 ${entry.arbiter} → ${entry.route}: ${entry.reason} [$time utt=${entry.utteranceId}]")
    }


    fun dismissTravelGuide(turn: String) {
        dismissGuide(turn)
    }

    /** 恢复在线/离线选择；旧版本保存的 DEMO_DEV 自动迁移为当前构建的在线环境。 */
    private fun restoreMode(): DemoMode {
        val name = runCatching {
            getApplication<Application>()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_MODE, null)
        }.getOrNull()
        return runCatching { DemoMode.valueOf(name ?: "") }.getOrDefault(DemoMode.DEMO_FULL)
    }

    /** 持久化当前模式（Task 58：重启/安装后保持选择，防云端链静默失联）。 */
    private fun persistMode(mode: DemoMode) {
        runCatching {
            getApplication<Application>()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_MODE, mode.name)
                .apply()
        }
    }

    private suspend fun closeSession(releaseHealth: Boolean = true) = withContext(NonCancellable) {
        navigationInput?.reset()
        inputListener?.unregister()
        inputListener = null
        initializationListener?.unregister()
        initializationListener = null
        observations?.cancel()
        observations = null
        val previous = session
        session = null
        dismissGuide = {}
        try {
            previous?.close()
        } finally {
            if (releaseHealth) {
                reporting?.let { healthRegistry.releaseGeneration(it.generation) }
                reporting = null
            }
        }
    }

    override fun onCleared() {
        navigationRuntime.close()
        cleared = true
        ++generation
        foreground = false
        vehicleContext.stopRefresh()
        dialogueManager.close()
        shutdownScope.launch {
            try {
                modeLock.withLock { closeSession() }
            } finally {
                shutdownScope.cancel()
            }
        }
        super.onCleared()
    }

    private companion object {
        const val TAG = "MainViewModel"

        /** 双模式配置资产；缺失策略由渠道决定。 */
        const val ASSET_DEMO_OFFLINE = "demo-offline.json"

        /** 模式持久化存储（Task 58：重启保持用户选择，防云端链静默失联）。 */
        const val PREFS_NAME = "autovoice_settings"
        const val KEY_MODE = "demo_mode"

        /** 竞速胜出方 UI 标志文本（Task 61）。 */
        const val WINNER_LOCAL = "端侧"
        const val WINNER_CLOUD = "云端"

    }
}

private fun NavigationTarget.coordinate(gps: Boolean = false) = NavigationRouteCoordinate(
    latitude, longitude, if (gps) NavigationCoordinateSystem.WGS84.name else coordinateSystem.name,
)
