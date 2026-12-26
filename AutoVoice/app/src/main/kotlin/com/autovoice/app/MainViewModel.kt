package com.autovoice.app

import com.autovoice.business.climate.ClimateAction
import com.autovoice.voicebusiness.navigation.*
import com.autovoice.app.navigation.*

import com.autovoice.dm.dialog.microphoneRoute
import com.autovoice.voiceengine.android.loadEngineConfiguration
import kotlinx.coroutines.withContext
import com.autovoice.business.vehicle.MockVehicleState
import com.autovoice.business.TravelGuideSnapshot
import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.content.Context
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.autovoice.app.BuildConfig
import com.autovoice.app.health.*
import com.autovoice.dm.dialog.DialogueSnapshot
import com.autovoice.dm.dialog.DialogueState
import com.autovoice.voicebusiness.navigation.NavigationOperation as TripOperation
import com.autovoice.voicecore.DemoConfig
import com.autovoice.voicecore.DecisionEntry
import com.autovoice.voicecore.health.*
import com.autovoice.voiceengine.api.CaptureEvent
import com.autovoice.voiceengine.api.MONO_INPUT_ZONE
import com.autovoice.voiceengine.api.RecognitionEvent
import com.autovoice.voiceengine.api.SUPPORTED_INPUT_ZONES
import com.autovoice.voiceengine.api.TextSubmission
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

internal enum class ExternalRouteAction { ADD, DELETE, FORGET }

/** UI projection of the active application session and its engine generation. */
class MainViewModel internal constructor(
    application: Application,
    sessionFactory: VoiceSessionFactory = AppVoiceAssembly(application),
    modes: ModeRepository = PreferencesModeRepository(application),
    navigation: NavigationLauncher = AndroidNavigationLauncher(application),
    managedCloud: Boolean = false,
    readConfiguration: (Context, String, String, String) -> DemoConfig = ::loadEngineConfiguration,
) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, managedCloud = true, readConfiguration = ::loadEngineConfiguration)

    internal val cloudAccess: CloudAccess? = if (managedCloud) CloudAccess(
        viewModelScope, BuildConfig.INVITE_ORIGIN, BuildConfig.SELF_HOSTED_GATEWAY,
        create = { com.autovoice.app.invite.AndroidInviteClient.create(application, BuildConfig.INVITE_ORIGIN) },
        switch = ::switchMode,
    ) else null

    private val session: VoiceSession? get() = sessions.session
    @Volatile private var foreground = false
    val vehicleState = MockVehicleState()

    fun controlClimate(action: ClimateAction) {
        vehicleState.controlClimate(action) ?: return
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
    private var addressResolution: Job? = null

    internal val navigationRuntime = com.autovoice.app.navigation.NavigationRuntime(
        getApplication(), BuildConfig.AMAP_ANDROID_KEY,
        position = { vehicleContext.routeOriginPosition()?.let {
            com.autovoice.voicebusiness.navigation.NavigationTarget("当前位置", it.latitude, it.longitude)
        } },
        refreshPosition = { vehicleContext.refresh(forSavedAddress = true) },
        publish = { state ->
            val before = _uiState.value.embedded
            _uiState.update { it.copy(embedded = state) }
            if (before.externalKey != state.externalKey || before.snapshot.active != state.snapshot.active || before.snapshot.search != state.snapshot.search ||
                before.freshProgress?.remainingVerified != state.freshProgress?.remainingVerified)
                onRouteUpdated(state.snapshot)
        },
        captureOperationRecorder = { session?.navigationRecorder() },
    )
    private val tripEditing = InTripEditing(
        active = { navigationRuntime.activeTrip() ?: navigationRuntime.externalTripKey() },
        external = { navigationRuntime.externalTripKey() != null },
        remaining = navigationRuntime::editableTrip,
        publish = { panel -> _uiState.update { it.copy(navigationPanel = panel) } },
        preview = navigationRuntime::previewEdit,
        along = navigationRuntime::currentSearch,
        searchAlong = { category, valid, complete ->
            viewModelScope.launch(Dispatchers.Main) {
                if (!valid()) return@launch
                val previous = uiState.value.embedded.snapshot.search?.operationId
                navigationRuntime.search(category)
                complete(navigationRuntime.currentSearch()?.takeIf { it.operationId != previous })
            }
        },
        activeRoute = { uiState.value.embedded.snapshot.active },
        commit = ::commitEdit,
    )

    private fun onRouteUpdated(snapshot: NavigationRouteSnapshot) {
        tripEditing.routeUpdated(snapshot)
    }

    private fun commitEdit(
        expected: String, route: NavigationTrip, evidence: List<EditEvidence>,
        identity: com.autovoice.business.api.TaskKey, ticket: InTripEditing.Ticket,
    ) {
        val finish = navigationRuntime.editVerification(expected, route, ticket)
        viewModelScope.launch(Dispatchers.Main) {
            for (item in evidence) {
                if (!ticket.pending()) return@launch
                val id = java.util.UUID.randomUUID().toString()
                val reference = com.autovoice.protocol.navigation.NavigationWire.Reference(
                    id, identity.base(), "edit-" + identity.ver)
                val response = session?.navigationGateway?.navigationQuery(mapOf(
                    "operationId" to id, "navigationContext" to reference, "action" to "REVALIDATE",
                    "queryRef" to item.query, "stopIds" to listOf(item.stop),
                    "candidateIds" to listOf(item.place.id), "evidenceRefs" to listOf(item.place.evidenceRef),
                ))
                if (response?.payload?.get("status")?.asString != "VALID") {
                    finish(false)?.let(::showDraftFeedback)
                    return@launch
                }
            }
            finish(true)?.let(::showDraftFeedback)
        }
    }

    private val navigationInput = NavigationInputController(
        editing = tripEditing,
        supportsEdit = { session?.navigationGateway?.supportsNavigationEdit == true },
        publish = { panel -> _uiState.update { it.copy(navigationPanel = panel) } },
        savedPlace = savedPlaces::snapshot,
        dispatch = ::dispatchNavigation,
        activeTrip = navigationRuntime::activeTrip,
        stopNavigation = navigationRuntime::stopTrip,
        stopExternal = navigationRuntime::stopExternalFromVoice,
        mapCommand = navigationRuntime::mapCommand,
        exitDialogue = {
            session?.exitCurrentDialogue()
            _uiState.update { it.withoutDialogue() }
            exits.tryEmit(Unit)
        },
        editSaved = ::handleSavedNavigationCommand,
        timerScope = viewModelScope,
    )

    private val navigationDispatch by lazy {
        NavigationDispatch(
            navigationInput, savedPlaces::snapshot, navigationRuntime::activeTrip,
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

    internal fun editExternalRoute(shown: NavigationRuntimeUi, action: ExternalRouteAction) {
        val key = shown.externalKey
        if (key != null && action == ExternalRouteAction.FORGET) {
            showDraftFeedback(navigationRuntime.forgetExternal(key))
            return
        }
        if (key == null || key != navigationRuntime.externalTripKey()) {
            showDraftFeedback("行程记录已变化，请重新选择")
            return
        }
        if (navigationInput.current != null) {
            showDraftFeedback("请先完成或取消当前导航任务")
            return
        }
        val input = tripEditing.capture()
        if (input.active != key) return showDraftFeedback("行程记录已变化，请重新选择")
        val command = if (action == ExternalRouteAction.ADD) "添加途经点" else "删除一个途经点"
        showDraftFeedback(tripEditing.accept(input, command, null))
    }

    internal fun editRoute(shown: NavigationRuntimeUi, alongIndex: Int?) {
        val snapshot = shown.snapshot
        val current = uiState.value.embedded.snapshot
        if (navigationInput.current != null || current.active != snapshot.active || current.stopping != null ||
            (alongIndex != null && current.search != snapshot.search)) {
            showDraftFeedback("当前任务或行程已变化，请重新选择")
            return
        }
        showDraftFeedback(tripEditing.fromMap(snapshot, alongIndex))
    }

    internal fun navigationDrawn(panel: NavigationPanel) {
        navigationInput.presented(panel)
    }

    internal fun navigationClick(panel: NavigationPanel, target: String?) {
        showDraftFeedback(navigationInput.click(panel, target)?.takeIf { it.isNotEmpty() })
    }

    private val chat = com.autovoice.business.ChatModeController(
        applyChatMode = { enabled -> session?.setRealtimeInput(enabled, _uiState.value.simulatedDoa) == true },
    )

    private fun showDraftFeedback(message: String?) {
        message?.let { _uiState.update { state -> state.copy(documentTurn = null, documentComplete = true, lastReplyText = it) } }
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
                updateSavedPlaces { copy(resolving = false, message = "未能解析当前位置的地址，请稍后重试") }
            } else {
                showSavedPlaceProposal(kind, savedPlaces.prepareSave(kind, place))
            }
        }
    }

    internal fun saveNavigationCandidate(panel: NavigationPanel, id: String, kind: SavedPlaceKind) {
        val place = navigationInput.takeForAddressBook(panel, id) ?: return
        clearSavedPlaceRequest()
        val point = place.point
        val target = NavigationTarget(place.name, point.lat, point.lon, NavigationCoordinateSystem.valueOf(point.crs.name))
        showSavedPlaceProposal(kind, savedPlaces.prepareSave(kind,
            SavedNavigationPlace(target, point.crs == com.autovoice.navigation.Crs.WGS84)))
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
            SavedPlaceProposal.UNKNOWN_LOCATION -> "未取得近期精确定位，请稍后重试"
            SavedPlaceProposal.UNSET -> "还没有设置${kind.label}"
            SavedPlaceProposal.STORAGE_UNAVAILABLE -> "暂时无法读取${kind.label}，请稍后重试"
        }
        updateSavedPlaces { copy(edit = edit, message = message, resolving = false) }
    }

    private fun updateSavedPlaces(update: SavedPlacesUiState.() -> SavedPlacesUiState) {
        _uiState.update { it.copy(savedPlaces = it.savedPlaces.update()) }
    }

    private fun handleSavedNavigationCommand(turnId: String, command: SavedPlaceCommand): String = when (command) {
        is SavedPlaceCommand.Navigate -> "请重新确认目的地"
        is SavedPlaceCommand.UseCurrentLocation -> {
            viewModelScope.launch { saveCurrentNavigationPlace(command.kind) }
            "请查看屏幕上的当前位置解析结果"
        }
        is SavedPlaceCommand.Delete -> {
            viewModelScope.launch { deleteSavedNavigationPlace(command.kind) }
            "请查看屏幕上的${command.kind.label}删除提示"
        }
    }

    private val sessions = VoiceSessionManager(
        scope = viewModelScope,
        sessionFactory = sessionFactory,
        healthRegistry = ProcessComponentHealth.registry,
        modes = modes,
        _uiState = _uiState,
        readConfiguration = { mode ->
            val online = BuildConfig.ONLINE_CONFIG_ASSET
            val asset = if (mode == DemoMode.DEMO_FULL) online else ASSET_DEMO_OFFLINE
            val config = readConfiguration(application, asset, online, BuildConfig.GATEWAY_AUTH_TOKEN)
            cloudAccess?.configure(config) ?: config
        },
        request = { cfg, health -> SessionRequest(
            cfg, health, vehicleState, vehicleContext, navigationInput,
            cloudAccess?.active?.takeIf { cfg.cloud.enabled },
        ) },
        callbacks = ::sessionCallbacks,
        beforeSwitch = { if (chat.isChatMode) setChatMode(false) },
        beforeClose = navigationInput::reset,
        onConnected = {
            handleDialogueState(it)
            if (foreground) onForeground()
        },
        onRecognition = ::onRecognition,
        onClosed = { dismissGuide = {} },
    )

    init {
        navigationRuntime.enableUnifiedNavigation(navigation::launch)
        refreshSavedPlaces()
        setMode(modes.load())
    }

    /** 切换模拟音区（主驾/副驾/左后/右后），重置当前轮并更新输入音区。 */
    fun selectSimulatedDoa(doa: Int) {
        if (doa !in SUPPORTED_INPUT_ZONES || doa == _uiState.value.simulatedDoa) return
        if (chat.isChatMode) setChatMode(false)
        navigationInput.reset()
        session?.selectSimulatedDoa(doa)
        clearSavedPlaceRequest()
        _uiState.update { it.withoutDialogue().copy(simulatedDoa = doa) }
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

    @Synchronized internal fun endAssistantInput() {
        if (chat.isChatMode) setChatMode(false) else {
            session?.cancelManualInput()
            session?.exitCurrentDialogue()
        }
        _uiState.update { it.withoutDialogue() }
    }

    private fun UiState.withoutDialogue() = copy(
        admittedTurn = null, documentTurn = null, documentComplete = true, revealClaim = null,
        overlayRevealClaim = null,
        lastRecognizedText = null, lastReplyText = null, lastWinner = null, cloudPending = false,
        followUp = FollowUpPhase.NONE,
    )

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
        val outcome = current.submitText(text)
        _uiState.update { VoiceUiReducer.textSubmitted(it, outcome) }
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
        setChatMode(false)
        vehicleContext.stopRefresh()
        session?.onBackground()
    }

    fun onPermissionDenied() {
        setChatMode(false)
        session?.onPermissionDenied()
    }
    fun clearPermissionHint() = onAudioPermissionGranted()

    private fun handleDialogueState(snapshot: DialogueSnapshot) {
        _uiState.update { if (it.chatMode) it else VoiceUiReducer.dialogue(it, snapshot) }
    }

    private var chatWatch: Job? = null
    @Volatile private var chatGeneration = 0L

    @Synchronized private fun setChatMode(enabled: Boolean, error: String? = null) {
        if (chat.isChatMode == enabled || enabled && !foreground) return
        val started = System.nanoTime()
        val owner = session
        if (!chat.setChatMode(enabled)) {
            _uiState.update { it.copy(chatError = "麦克风启动失败，请检查权限后重新进入闲聊",
                chatReady = false, recording = false, sessionState = VoiceUiPhase.IDLE, followUp = FollowUpPhase.NONE) }
            return
        }
        val generation = ++chatGeneration
        chatWatch?.cancel()
        chatWatch = null
        if (!enabled) owner?.exitCurrentDialogue()
        Log.i("RealtimeChat", "mode=$enabled record=${_uiState.value.admittedTurn} failure=${error != null}")
        _uiState.update {
            it.copy(chatMode = enabled, chatReady = false, chatError = error,
                recording = enabled, sessionState = VoiceUiPhase.IDLE, followUp = FollowUpPhase.NONE)
        }
        if (enabled && owner != null) {
            chatWatch = viewModelScope.launch(Dispatchers.Main) {
                monitorChat(owner.captureState, owner.playbackSpeaking, started,
                    phase = { speaking ->
                        _uiState.update { state ->
                            if (generation != chatGeneration || !state.chatMode) state else state.copy(chatReady = true,
                                sessionState = if (speaking) VoiceUiPhase.SPEAKING else VoiceUiPhase.LISTENING)
                        }
                    },
                    end = { reason ->
                        synchronized(this@MainViewModel) {
                            if (chatGeneration == generation) setChatMode(false, reason)
                        }
                    })
            }
        }
    }

    fun setMode(mode: DemoMode) = cloudAccess?.select(mode) ?: switchMode(mode)
    private fun switchMode(mode: DemoMode): Unit = sessions.setMode(mode)

    private fun sessionCallbacks(current: () -> Boolean): SessionCallbacks {
        fun updateUi(change: (UiState) -> UiState) {
            _uiState.update { state -> if (current()) change(state) else state }
        }
        return SessionCallbacks(
            sink = { if (current()) addDecision(it) },
            onVehicleApplied = { updateUi { it.copy(vehicle = VehicleUiState.from(vehicleState)) } },
            // A live transcript for the new command can arrive before admission.
            onCommandAdmitted = { turn -> updateUi { it.copy(admittedTurn = turn, documentTurn = null, documentComplete = true, lastReplyText = null, lastWinner = null) } },
            onLocalRecognized = { text -> updateUi { it.copy(lastRecognizedText = text) } },
            onDocumentReply = { turn, text, done -> updateUi { it.withDocument(turn, text, done) } },
            onReplyText = { text -> updateUi { it.withReply(text) } },
            onCloudPending = { pending -> updateUi { it.copy(cloudPending = pending) } },
            onConversationMode = { if (current()) setChatMode(it) },
            onDialogueState = { if (current()) handleDialogueState(it) },
            onDialogueExit = {
                if (current()) {
                    updateUi { it.withoutDialogue() }
                    exits.tryEmit(Unit)
                }
            },
            onTextInputError = { error -> updateUi { it.copy(textInputError = error) } },
            onGuideChanged = { guide -> updateUi { it.copy(travelGuide = guide) } },
            bindGuideDismiss = { if (current()) dismissGuide = it },
            onReset = {
                if (current()) {
                    navigationInput.reset()
                    session?.resetDialogue()
                }
            },
            onFollowUpUnavailable = { window ->
                if (current() && session?.snapshot?.value?.microphoneRoute() == window) {
                    session?.onSessionExpired(window.sessionId)
                }
            },
        )
    }

    private fun onRecognition(event: RecognitionEvent) {
        if (!foreground) return
        when (event) {
            is RecognitionEvent.Wake -> {
                _uiState.update { it.withoutDialogue() }
                if (event.event.keyword.isNotBlank()) onKeyword?.invoke()
            }
            is RecognitionEvent.Audio -> {
                val detected = event.event is CaptureEvent.Opened
                _uiState.update { it.copy(speechDetected = detected) }
                if (detected) vehicleContext.refresh()
            }
            else -> Unit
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

    override fun onCleared() {
        cloudAccess?.active?.revoke()
        if (chat.isChatMode) setChatMode(false)
        navigationRuntime.close()
        sessions.shutdown {
            foreground = false
            vehicleContext.stopRefresh()
        }
        super.onCleared()
    }

    private companion object {
        const val TAG = "MainViewModel"

        /** 双模式配置资产；缺失策略由渠道决定。 */
        const val ASSET_DEMO_OFFLINE = "demo-offline.json"

        /** 竞速胜出方 UI 标志文本（Task 61）。 */
        const val WINNER_LOCAL = "端侧"
        const val WINNER_CLOUD = "云端"

    }
}

// The activity and the floating assistant can be composed at the same time.
internal fun UiState.withDocument(turn: String, text: String, done: Boolean): UiState {
    if (turn != admittedTurn || (documentTurn == turn && documentComplete && !done)) return this
    return copy(
        documentTurn = turn, documentComplete = done, lastReplyText = text,
        revealClaim = if (documentTurn == turn) revealClaim else java.util.concurrent.atomic.AtomicBoolean(),
        overlayRevealClaim = if (documentTurn == turn) overlayRevealClaim else java.util.concurrent.atomic.AtomicBoolean(),
    )
}

internal fun UiState.withReply(text: String): UiState {
    if (documentTurn != null && lastReplyText == text) return this
    // Audio replies can deliver the entire caption in one callback.
    if (admittedTurn != null && com.autovoice.app.ui.longAnswer(text)) {
        return withDocument(admittedTurn, text, true)
    }
    return copy(documentTurn = null, documentComplete = true, lastReplyText = text)
}
