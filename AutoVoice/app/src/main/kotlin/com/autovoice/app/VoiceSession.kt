package com.autovoice.app

import com.autovoice.business.TravelGuideSnapshot
import com.autovoice.business.vehicle.MockVehicleState
import com.autovoice.business.vehicle.VehicleContextProvider
import com.autovoice.voicebusiness.dialog.DialogueSnapshot
import com.autovoice.app.navigation.NavigationInputController
import com.autovoice.voicecore.DemoConfig
import com.autovoice.voicecore.health.ChannelComponentReporting
import com.autovoice.voiceengine.api.*
import com.autovoice.voiceengine.arbiter.DecisionSink
import kotlinx.coroutines.flow.StateFlow

internal interface VoiceSession {
    val navigationGateway: com.autovoice.common.GatewayConnectionOwner?
    fun navigationRecorder(): ((com.autovoice.app.navigation.NavigationOperationSample) -> Unit)?
    fun dismissNews()
    val snapshot: StateFlow<DialogueSnapshot>
    val captureState: StateFlow<CaptureState>
    val playbackSpeaking: StateFlow<Boolean>

    fun registerInitializationListener(listener: InitializationListener): Registration
    fun registerRecognitionListener(listener: RecognitionListener): Registration
    fun onForeground(audioPermissionGranted: Boolean)
    fun onAudioPermissionGranted(foreground: Boolean)
    fun onPermissionDenied()
    fun onBackground()
    fun startManualInput(doa: Int)
    fun finishManualInput()
    fun pauseGuideCapture()
    fun startAssistantInput(doa: Int): Boolean
    fun cancelManualInput()
    fun setRealtimeInput(enabled: Boolean, doa: Int): Boolean
    fun setInputZone(doa: Int)
    fun selectSimulatedDoa(doa: Int)
    fun setPlaybackSpeaking(speaking: Boolean)
    fun setWeakNetwork(enabled: Boolean)
    fun submitText(text: String): TextSubmission
    fun exitCurrentDialogue()
    fun resetDialogue()
    fun onSessionExpired(sessionId: String)
    suspend fun close()
}

internal fun interface VoiceSessionFactory {
    suspend fun create(request: SessionRequest, callbacks: SessionCallbacks): VoiceSession
}

internal class SessionRequest(
    val cfg: DemoConfig,
    val reporting: ChannelComponentReporting,
    val vehicle: MockVehicleState,
    val vehicleContext: VehicleContextProvider,
    val navigationInput: NavigationInputController,
    val cloudSession: CloudSession? = null,
)

internal class SessionCallbacks(
    val sink: DecisionSink,
    val onVehicleApplied: () -> Unit,
    val onLocalRecognized: (String?) -> Unit,
    val onDocumentReply: (String, String, Boolean) -> Unit,
    val onCommandAdmitted: (String) -> Unit,
    val onReplyText: (String) -> Unit,
    val onCloudPending: (Boolean) -> Unit,
    val onConversationMode: (Boolean) -> Unit,
    val onDialogueState: (DialogueSnapshot) -> Unit,
    val onDialogueExit: () -> Unit,
    val onTextInputError: (String) -> Unit,
    val onGuideChanged: (TravelGuideSnapshot) -> Unit,
    val bindGuideDismiss: ((String) -> Unit) -> Unit,
    val onReset: () -> Unit,
    val onFollowUpUnavailable: (MicrophoneRoute.FollowUp) -> Unit,
)
