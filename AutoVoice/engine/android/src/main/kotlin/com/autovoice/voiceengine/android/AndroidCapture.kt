package com.autovoice.voiceengine.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.util.Log
import com.autovoice.voicecore.audio.RenderReferenceSink
import com.autovoice.audiofrontend.capture.AudioRecorder
import com.autovoice.audiofrontend.capture.TestAudioSource
import com.autovoice.engine.channels.MicrophoneEvents
import com.autovoice.engine.channels.MicrophoneRouter
import com.autovoice.engine.channels.RecordingLifecycleSnapshot
import com.autovoice.engine.channels.SelectedSpeechChannel
import com.autovoice.engine.channels.SpeechChannel
import com.autovoice.engine.channels.WakeWordFactory
import com.autovoice.engine.channels.loadChannelConfig
import com.autovoice.voicecore.DemoConfig
import com.autovoice.voicecore.health.ChannelComponentReporting
import com.autovoice.voicecore.health.Health
import com.autovoice.voicecore.health.ErrorCode
import com.autovoice.voiceengine.api.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/** Validates the selected flavor's asset, including its missing-asset policy. */
fun loadEngineConfiguration(context: Context, asset: String, onlineAsset: String, authToken: String): DemoConfig =
    loadChannelConfig(SelectedSpeechChannel.create(), asset, onlineAsset, authToken, {
        context.assets.open(asset).bufferedReader().use { it.readText() }
    }, { Log.w("VoiceEngine", "Missing configuration asset $asset") })

internal class AndroidCapture(
    private val context: Context,
    private val cfg: DemoConfig,
    private val channel: SpeechChannel,
    private val reporting: ChannelComponentReporting,
    scope: CoroutineScope,
    pipeline: SpeechPipeline,
    private val onState: (CaptureState) -> Unit = {},
    onReset: () -> Unit = {},
    onFollowUpUnavailable: (MicrophoneRoute.FollowUp) -> Unit = {},
    debug: Boolean = false,
) : EngineCapture {
    private val state = MutableStateFlow(CaptureState())
    override val captureState = state.asStateFlow()
    @Volatile private var doa = MONO_INPUT_ZONE
    @Volatile private var speaking = false
    @Volatile private var active = false
    private val testSource = TestAudioSource.fromConfig(context, cfg.testAudio)
    private val recorder = AudioRecorder(
        context, testAudioAsset = cfg.testAudio, testAudioSource = testSource, vadConfig = cfg.vad, ecnr = cfg.ecnr,
        frontendFactory = reporting.safeFrontendFactory(channel.frontendFactory), vadFactory = channel.vadFactory,
        captureEffectsFactory = channel.capturePolicy.effectsFactory, audioSource = channel.capturePolicy.audioSource,
        captureReporter = reporting.reporter("capture"), aecReporter = reporting.reporter("aec"),
        auxVadReporter = reporting.reporter("vad.aux"),
    )
    override val recordingEnabled get() = active
    override val renderSink: RenderReferenceSink get() = recorder
    override val hasPermission: Boolean get() = testSource != null ||
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    override val captureReady: Boolean get() {
        val status = reporting.registry.snapshot.value.components["capture"]
        // A recorded denial can outlive permission recovery until the next device open.
        return prerequisitesReady && (status?.health != Health.UNAVAILABLE ||
            status.error?.code == ErrorCode.MIC_PERMISSION_DENIED)
    }
    private val prerequisitesReady: Boolean get() = hasPermission && recorder.frontendUnavailableReason == null &&
        (testSource != null || AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT) > 0)

    private lateinit var router: MicrophoneRouter
    init {
        val wake = try {
            WakeWordFactory.create(context, { word -> scope.launch { router.deliverWake(word) } },
                { error -> scope.launch { router.deliverWakeError(error) } }, { reporting })
        } catch (failure: Throwable) {
            recorder.close()
            throw failure
        }
        try {
            router = MicrophoneRouter(recorder, wake, object : MicrophoneEvents {
                override val microphoneRoute get() = router.currentRoute
                override fun onWake(keyword: String) = pipeline.onWake(keyword, doa)
                override fun onListeningStart(interruptPlayback: Boolean) = pipeline.onListeningStart(interruptPlayback, doa)
                override fun onListeningStart(interruptPlayback: Boolean, entryType: String) =
                    pipeline.onListeningStart(interruptPlayback, doa, entryType)
                override fun onListeningStop() = pipeline.onListeningStop()
                override fun onVadStart() = pipeline.onVadStart()
                override fun onVadEnd() = pipeline.onVadEnd()
                override fun appendStreamingCloudAudio(block: ByteArray) = pipeline.appendStreamingCloudAudio(block)
                override fun finishStreamingCloudAudio() = pipeline.finishStreamingCloudAudio()
                override fun cancelStreamingCloudAudio() = pipeline.cancelStreamingCloudAudio()
                override fun onCloudSegment(segment: ByteArray) = pipeline.onCloudSegment(segment)
                override fun onTurnSegment(segment: ByteArray) = pipeline.onTurnSegment(segment)
                override fun appendRealtimeChatAudio(block: ByteArray) = pipeline.appendRealtimeChatAudio(block)
                override fun startRealtimeChat() = pipeline.startRealtimeChat(doa)
                override fun startRealtimeChat(signal: (ChatSignal) -> Unit) = pipeline.startRealtimeChat(doa, signal)
                override fun finishRealtimeChat() = pipeline.finishRealtimeChat()
                override fun onFollowUpUnavailable(route: MicrophoneRoute.FollowUp) = onFollowUpUnavailable.invoke(route)
                override fun onCaptureStartFailed() = onReset()
                override fun onBackgrounded() = onReset()
                override fun onChatModeEnded() = onReset()
            }, scope, { speaking }, ::publish, onLocalSegment = { pcm ->
                if (debug) runCatching { File(context.filesDir, "local-${System.currentTimeMillis()}.pcm").writeBytes(pcm) }
                    .onFailure { Log.w("VoiceEngine", "PCM diagnostic write failed", it) }
            }, onLog = { Log.i("VoiceEngine", it) }, onWakeError = { Log.w("VoiceEngine", "Wake unavailable", it) })
            if (!hasPermission) permissionChanged(false)
        } catch (failure: Throwable) {
            try { wake.close() } finally { recorder.close() }
            throw failure
        }
    }

    private fun publish(snapshot: RecordingLifecycleSnapshot) {
        val features = channel.capabilities
        val next = CaptureState(
            snapshot.recording, snapshot.wakeListening, snapshot.permissionRequired, snapshot.vadUnavailable,
            snapshot.openMicBargeInAvailable, snapshot.wakeError, snapshot.chatMode,
            recorder.frontendUnavailableReason != null, features.auxiliaryBridgeAvailable,
            features.localBridgeAvailable, features.openMicDeviceValidated, snapshot.chatReady, snapshot.chatActivity,
        )
        state.value = next
        onState(next)
    }

    override fun startRecording(): Boolean {
        if (!prerequisitesReady) return false
        if (active && !captureReady) stopRecording()
        // A test asset only produces samples within an input turn.
        active = if (testSource != null) true else router.startRecording()
        return active
    }

    override fun stopRecording() {
        active = false
        router.stopRecording()
    }

    override fun startManualInput(doa: Int) {
        if (!active || doa !in SUPPORTED_INPUT_ZONES) return
        this.doa = doa
        router.startManualTurn(requirePhysicalCapture = testSource == null)
    }
    override fun finishManualInput() = router.stopTurn()
    override fun startAssistantInput(doa: Int): Boolean {
        if (!active || doa !in SUPPORTED_INPUT_ZONES) return false
        this.doa = doa
        router.startAssistantTurn()
        return router.isRecording
    }
    override fun cancelManualInput() = router.cancelTurn()
    override fun setRoute(route: MicrophoneRoute) = router.applyRoute(route)
    override fun setRealtimeInput(enabled: Boolean, doa: Int): Boolean {
        if (enabled && (!active || doa !in SUPPORTED_INPUT_ZONES)) return false
        if (doa in SUPPORTED_INPUT_ZONES) this.doa = doa
        return router.setChatMode(enabled)
    }
    override fun setInputZone(doa: Int) {
        if (doa in SUPPORTED_INPUT_ZONES) this.doa = doa
    }
    override fun setPlaybackSpeaking(speaking: Boolean) {
        this.speaking = speaking
        router.setPlaybackSpeaking(speaking)
    }
    override fun permissionChanged(granted: Boolean) {
        if (granted || testSource != null) {
            router.clearPermissionHint()
        } else {
            if (active) stopRecording()
            recorder.reportPermissionDenied()
            router.onPermissionDenied()
        }
    }
    override fun close() { active = false; router.close() }
}
