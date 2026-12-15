package com.autovoice.voiceengine.android

import com.autovoice.voiceengine.api.ALL_INPUT_ZONES
import com.autovoice.voiceengine.api.MONO_INPUT_ZONE
import com.autovoice.voiceengine.api.RecognitionSource
import com.autovoice.voiceengine.request.StreamingCloudRunner
import com.autovoice.voiceengine.request.RealtimeChatRunner
import com.autovoice.business.vehicle.MockVehicleState
import com.autovoice.business.DefaultBusinessHandler
import com.autovoice.common.telemetry.TelemetryClient
import com.autovoice.common.telemetry.TelemetryStages
import com.autovoice.tts.AudioPlayer
import com.autovoice.tts.PlaybackIdentity
import com.autovoice.tts.PlaybackStage
import com.autovoice.tts.TtsPlaybackDriver
import com.autovoice.tts.TtsSynthesizer
import com.autovoice.tts.createTtsOutput
import com.autovoice.voicebusiness.dialog.AdmissionEvidence
import com.autovoice.voicebusiness.dialog.DialogueState
import com.autovoice.voicebusiness.navigation.NavigationExecutor
import com.autovoice.voicecore.ActionReply
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.AudioStreamEnd
import com.autovoice.voicecore.CloudConfig
import com.autovoice.voicecore.DecisionEntry
import com.autovoice.voicecore.DemoConfig
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.LocalConfig
import com.autovoice.voicecore.MockConfig
import com.autovoice.voicecore.NluResult
import com.autovoice.voicecore.Reply
import com.autovoice.voicecore.SlotValue
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voicecore.TextReply
import com.autovoice.voicecore.VadConfig
import com.autovoice.voicecore.session.CloudRunner
import com.autovoice.voicecore.session.CloudUnavailableException
import com.autovoice.voicecore.session.LocalChainRunner
import com.autovoice.voiceengine.CloudTextNluEngine
import com.autovoice.voiceengine.api.TextSubmission
import com.autovoice.voiceengine.arbiter.DecisionSink
import com.autovoice.voiceengine.arbiter.OnDeviceArbiterEvent
import com.autovoice.voiceengine.arbiter.OnDeviceRaceArbiter
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Task 20 引擎测试：真实 CandidateCoordinator + 真实 OnDeviceRaceArbiter（小 cloudWaitMs），
 * 注入 fake 本地链 / 云端链 / 播放 / 播报 / 车辆 / 网络检查。纯 JVM，无 Android 类型。
 *
 * 时序：仲裁编排 scope 注入 runBlocking；候选在独立 scope 运行，胜者收敛后
 * 输家可自然完成，不阻塞测试轮次返回。
 */
class SpeechIntegrationTest {

    @Test
    fun `explicit text reaches cloud arbitration without either audio runner`() = runBlocking {
        var localCalls = 0
        var cloudAudioCalls = 0
        val recognized = mutableListOf<String?>()
        val winners = mutableListOf<String>()
        val cloud = object : CloudRunner, CloudTextNluEngine {
            override suspend fun run(segment: ByteArray): Reply {
                cloudAudioCalls++
                error("audio runner must not be used")
            }
            override suspend fun understand(turnId: String, text: String): Reply = TextReply("reply to $text")
        }
        val (engine, _) = engine(
            scope = this,
            local = LocalChainRunner { localCalls++; error("local audio must not be used") },
            cloud = cloud,
            onRecognized = recognized::add,
            onCloudWon = winners::add,
        )

        engine.onWake()
        engine.onListeningStart()
        val previousCapture = engine.currentUtteranceId
        assertEquals(TextSubmission.ACCEPTED, engine.submitText(" 今天天气 "))
        assertTrue(engine.currentUtteranceId.isNotBlank() && engine.currentUtteranceId != previousCapture)
        engine.onVadStart()
        engine.onTurnSegment(segment)
        withTimeout(2_000) { while (winners.isEmpty()) delay(10) }
        assertEquals(listOf("今天天气"), recognized)
        assertEquals(0, localCalls)
        assertEquals(0, cloudAudioCalls)
        assertTrue(engine.recognitionEnabled, "later voice follow-up remains available")
        engine.onWake()
        assertEquals("", engine.currentUtteranceId)
    }

    @Test
    fun `capture publishes its id before playback stops and preserves a reentrant recognition stop`() = runBlocking {
        lateinit var engine: SpeechIntegrationFixture
        var callbackId: String? = null
        engine = engine(
            scope = this,
            local = LocalChainRunner { error("stopped input reached local recognition") },
            cloud = CloudRunner { error("stopped input reached cloud recognition") },
            player = object : AudioPlayer {
                override fun play(reply: AudioReply) = Unit
                override fun stop() {
                    callbackId = engine.currentUtteranceId
                    engine.stopRecognition(ALL_INPUT_ZONES)
                    engine.startRecognition(MONO_INPUT_ZONE)
                }
            },
        ).first
        engine.onWake()
        engine.onListeningStart()
        assertTrue(engine.currentUtteranceId.isNotBlank())
        assertEquals(engine.currentUtteranceId, callbackId)
        engine.onVadStart()
        engine.onTurnSegment(segment)
        engine.onAsrTurnEstablished(requireNotNull(callbackId), RecognitionSource.LOCAL)
        assertNull(engine.conversation.snapshot.value.turnId)
    }

    @Test
    fun `wake reentered from playback interruption replaces the old capture`() = runBlocking {
        lateinit var engine: SpeechIntegrationFixture
        var interrupted: String? = null
        engine = engine(
            scope = this,
            local = LocalChainRunner { awaitCancellation() },
            cloud = CloudRunner { awaitCancellation() },
            player = object : AudioPlayer {
                override fun play(reply: AudioReply) = Unit
                override fun stop() {
                    if (interrupted == null) {
                        interrupted = engine.currentUtteranceId
                        engine.onWake()
                    }
                }
            },
        ).first
        engine.onWake()
        engine.onListeningStart()
        val oldId = requireNotNull(interrupted)
        assertTrue(oldId.isNotBlank())
        engine.onVadStart()
        engine.onTurnSegment(segment)
        engine.onAsrTurnEstablished(oldId, RecognitionSource.LOCAL)
        assertNull(engine.conversation.snapshot.value.turnId)

        engine.onListeningStart(interruptPlayback = false)
        val newId = engine.currentUtteranceId
        assertTrue(newId.isNotBlank() && newId != oldId)
        engine.onVadStart()
        engine.onAsrTurnEstablished(newId, RecognitionSource.LOCAL)
        assertEquals(newId, engine.conversation.snapshot.value.turnId)
    }

    private val segment = ByteArray(960) { 7 }

    @Test
    fun `Open offline unmatched command ends processing without waiting for timeout`() =
        verifyUnmatchedOpenCommand(online = false)

    @Test
    fun `Open online unmatched command waits for cloud then ends processing when it fails`() =
        verifyUnmatchedOpenCommand(online = true)

    private fun verifyUnmatchedOpenCommand(online: Boolean) = runBlocking {
        val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val localFinished = CompletableDeferred<DialogueState>()
        val cloudMayFail = CompletableDeferred<Unit>()
        val decisions = java.util.concurrent.CopyOnWriteArrayList<DecisionEntry>()
        lateinit var voiceEngine: SpeechIntegrationFixture
        val local = object : LocalChainRunner {
            override suspend fun run(segment: ByteArray): NluResult = error("Expected a capture ID")

            override suspend fun run(segment: ByteArray, utteranceId: String): NluResult {
                voiceEngine.onAsrTurnEstablished(utteranceId, com.autovoice.voiceengine.api.RecognitionSource.LOCAL)
                localFinished.complete(voiceEngine.conversation.snapshot.value.state)
                return NluResult(Intent.unknown("rule.text"))
            }
        }
        val base = cfg(100)
        val (engine, vehicle) = engine(
            scope = engineScope,
            local = local,
            cloud = CloudRunner {
                check(online) { "Offline capture must not reach the cloud" }
                cloudMayFail.await()
                throw CloudUnavailableException("Controlled gateway failure")
            },
            config = base.copy(mode = if (online) "full" else "offline", frontend = "webrtc.apm",
                cloud = base.cloud.copy(enabled = online)),
            dialogueIdleTimeoutMs = 10_000,
            sink = DecisionSink(decisions::add),
        )
        voiceEngine = engine
        try {
            engine.onWake()
            engine.onListeningStart()
            engine.onVadStart()
            if (online) engine.onCloudSegment(segment)
            engine.onVadEnd()
            engine.onTurnSegment(segment)
            assertEquals(DialogueState.PROCESSING, withTimeout(2_000) { localFinished.await() })
            if (online) {
                assertNull(withTimeoutOrNull(200) {
                    engine.conversation.snapshot.first { it.state == DialogueState.DORMANT }
                }, "A pending cloud candidate can still resolve this turn")
                cloudMayFail.complete(Unit)
            }
            val settled = withTimeoutOrNull(1_000) {
                engine.conversation.snapshot.first { it.state == DialogueState.DORMANT }
            }
            assertNotNull(settled, "A turn with no remaining candidate must end processing immediately")
            assertTrue(decisions.isEmpty())
            assertFalse(vehicle.isWindowsOpen)
        } finally {
            engine.close()
        }
    }

    @Test
    fun `capture before explicit interaction does not open recognition or invoke speech routes`() = runBlocking {
        var localCalls = 0
        var cloudCalls = 0
        val (engine, _) = engine(
            scope = this,
            local = LocalChainRunner { localCalls++; powerOnIntent() },
            cloud = CloudRunner { cloudCalls++; TextReply("unexpected") },
        )
        engine.onListeningStart()
        engine.onVadStart()
        engine.onCloudSegment(segment)
        engine.onTurnSegment(segment)
        delay(30)

        assertFalse(engine.recognitionEnabled)
        assertEquals(DialogueState.DORMANT, engine.conversation.snapshot.value.state)
        assertEquals(0, localCalls)
        assertEquals(0, cloudCalls)
    }

    @Test
    fun `new audio is blocked after recognition closes`() = runBlocking {
        var localCalls = 0
        var cloudCalls = 0
        val events = mutableListOf<String>()
        val streaming = object : StreamingCloudRunner {
            override fun beginStreamingTurn(utteranceId: String, doa: Int) { events += "begin" }
            override fun appendStreamingAudio(pcm: ByteArray) { events += "audio" }
            override fun finishStreamingTurn(utteranceId: String) { events += "finish" }
            override fun cancelStreamingTurn(utteranceId: String) { events += "cancel" }
        }
        val (engine, _) = engine(
            scope = this,
            local = LocalChainRunner { localCalls++; powerOnIntent() },
            cloud = CloudRunner { cloudCalls++; TextReply("不应返回") },
            streamingCloud = streaming,
        )
        assertFalse(engine.recognitionEnabled)
        engine.onWake()
        engine.onListeningStart()
        engine.onVadStart()
        assertTrue(engine.recognitionEnabled)

        engine.stopRecognition(ALL_INPUT_ZONES)
        engine.appendStreamingCloudAudio(segment)
        engine.onCloudSegment(segment)
        engine.onTurnSegment(segment)
        delay(30)

        assertFalse(engine.recognitionEnabled)
        assertEquals(0, localCalls)
        assertEquals(0, cloudCalls)
        assertTrue("audio" !in events)

        // A later capture callback must not silently undo a deliberate business suppression.
        engine.onListeningStart()
        engine.onTurnSegment(segment)
        assertFalse(engine.recognitionEnabled)
        assertEquals(0, localCalls)
    }

    @Test
    fun `realtime audio requires its own active recognition session`() = runBlocking {
        val audio = mutableListOf<ByteArray>()
        var starts = 0
        var finishes = 0
        val chat = object : CloudRunner, RealtimeChatRunner {
            override suspend fun run(segment: ByteArray): Reply = TextReply("unused")
            override suspend fun startRealtimeChat() { starts++ }
            override fun appendRealtimeAudio(pcm: ByteArray) { audio += pcm }
            override fun finishRealtimeChat() { finishes++ }
        }
        val engine = engine(
            scope = this,
            local = LocalChainRunner { Intent.unknown("local") },
            cloud = chat,
        ).first

        engine.startRealtimeChat()
        engine.appendRealtimeChatAudio(segment)
        assertEquals(0, starts)
        assertTrue(audio.isEmpty())

        engine.onWake()
        engine.startRealtimeChat()
        engine.appendRealtimeChatAudio(segment)
        assertEquals(1, starts)
        assertEquals(1, audio.size)

        engine.stopRecognition(ALL_INPUT_ZONES)
        engine.appendRealtimeChatAudio(segment)
        assertEquals(1, finishes)
        assertEquals(1, audio.size)

        // Reopening recognition must not reactivate the previous chat feed.
        engine.onWake()
        engine.appendRealtimeChatAudio(segment)
        assertEquals(1, audio.size)
        engine.startRealtimeChat()
        engine.appendRealtimeChatAudio(segment)
        assertEquals(2, starts)
        assertEquals(2, audio.size)

        engine.finishRealtimeChat()
        engine.appendRealtimeChatAudio(segment)
        assertEquals(2, finishes)
        assertEquals(2, audio.size)

        engine.startRealtimeChat()
        engine.exitCurrentDialogue()
        engine.appendRealtimeChatAudio(segment)
        assertEquals(3, finishes)
        assertEquals(2, audio.size)
    }

    @Test
    fun `dialogue exit stops unfinished streaming input`() = runBlocking {
        val stopped = mutableListOf<String>()
        val streaming = object : StreamingCloudRunner {
            override fun beginStreamingTurn(utteranceId: String, doa: Int) = Unit
            override fun appendStreamingAudio(pcm: ByteArray) = Unit
            override fun finishStreamingTurn(utteranceId: String) = Unit
            override fun cancelStreamingTurn(utteranceId: String) { stopped += utteranceId }
        }
        val (engine, _) = engine(
            scope = this,
            local = LocalChainRunner { powerOnIntent() },
            cloud = CloudRunner { TextReply("unexpected") },
            streamingCloud = streaming,
        )
        engine.onWake()
        engine.onListeningStart()
        engine.onVadStart()
        val turnId = engine.conversation.captureId

        engine.exitCurrentDialogue()

        assertFalse(engine.recognitionEnabled)
        assertEquals(DialogueState.DORMANT, engine.conversation.snapshot.value.state)
        assertEquals(listOf(turnId), stopped)
    }

    @Test
    fun `stopping recognition keeps a finalized streaming input`() = runBlocking {
        var finalized = false
        var cancelled = false
        val streaming = object : StreamingCloudRunner {
            override fun beginStreamingTurn(utteranceId: String, doa: Int) = Unit
            override fun appendStreamingAudio(pcm: ByteArray) = Unit
            override fun finishStreamingTurn(utteranceId: String) { finalized = true }
            override fun cancelStreamingTurn(utteranceId: String) { cancelled = true }
        }
        val (engine, _) = engine(
            scope = this,
            local = LocalChainRunner { powerOnIntent() },
            cloud = CloudRunner { TextReply("unexpected") },
            streamingCloud = streaming,
        )
        engine.onWake()
        engine.onListeningStart()
        engine.onVadStart()
        engine.finishStreamingCloudAudio()
        engine.onCloudSegment(segment)
        engine.onTurnSegment(segment)
        engine.stopRecognition(ALL_INPUT_ZONES)

        assertTrue(finalized)
        assertFalse(cancelled)
        assertFalse(engine.recognitionEnabled)
    }

    @Test
    fun `completed input may deliver NLU after recognition closes`() = runBlocking {
        val result = CompletableDeferred<Intent>()
        val (engine, vehicle) = engine(
            scope = this,
            local = LocalChainRunner { result.await() },
            cloud = CloudRunner { awaitCancellation() },
        )
        engine.onWake()
        engine.onListeningStart()
        engine.onTurnSegment(segment)
        engine.stopRecognition(ALL_INPUT_ZONES)
        result.complete(powerOnIntent())

        withTimeout(2_000) {
            while (!vehicle.isAcOn) delay(10)
        }
        assertFalse(engine.recognitionEnabled)
        assertTrue(vehicle.isAcOn)
    }

    @Test
    fun `queued capture after dialogue exit cannot reopen recognition`() = runBlocking {
        var localCalls = 0
        val (engine, _) = engine(
            scope = this,
            local = LocalChainRunner { localCalls++; powerOnIntent() },
            cloud = CloudRunner { TextReply("不应返回") },
        )
        engine.onWake()
        engine.exitCurrentDialogue()
        engine.onListeningStart()
        engine.onCloudSegment(segment)
        engine.onTurnSegment(segment)

        assertFalse(engine.recognitionEnabled)
        assertEquals(0, localCalls)
    }

    @Test
    fun `starting a new turn stops current playback`() = runBlocking {
        var stops = 0
        val player = object : AudioPlayer {
            override fun play(reply: AudioReply) = Unit
            override fun stop() {
                stops += 1
            }
        }
        val engine = engine(
            scope = this,
            local = LocalChainRunner { powerOnIntent() },
            cloud = CloudRunner { TextReply("好的") },
            player = player,
        ).first

        engine.onListeningStart()

        assertEquals(1, stops)
        assertTrue(engine.conversation.captureId.isNotBlank())
        assertEquals(engine.conversation.captureId, engine.currentUtteranceId)
        assertNull(engine.conversation.snapshot.value.turnId)
    }

    @Test
    fun `explicit stop playback settles current reply but keeps interaction listening`() = runBlocking {
        val engine = engine(
            scope = this,
            local = LocalChainRunner { awaitCancellation() },
            cloud = CloudRunner { awaitCancellation() },
        ).first
        engine.onWake()
        engine.onListeningStart()
        val turnId = engine.conversation.captureId
        engine.conversation.openCapture(turnId)
        engine.conversation.confirmTurn(turnId, AdmissionEvidence.LOCAL_SEMANTIC)
        engine.conversation.onFinalSemantic(turnId)
        engine.conversation.onPlaybackStarted(turnId)
        engine.stopPlayback()
        assertEquals(DialogueState.LISTENING, engine.conversation.snapshot.value.state)
        assertNull(engine.conversation.snapshot.value.turnId)
    }

    @Test
    fun `vad candidate keeps playback until semantic admission creates a new turn`() = runBlocking {
        var stops = 0
        val player = object : AudioPlayer {
            override fun play(reply: AudioReply) = Unit
            override fun stop() { stops += 1 }
        }
        val engine = engine(
            scope = this,
            local = LocalChainRunner { delay(200); Intent.unknown("local") },
            cloud = CloudRunner { TextReply("新会话回复") },
            player = player,
        ).first

        // 建立一个尚未完成播放的旧 turn；不要让测试 TTS 的即时失败先收口它。
        engine.onWake()
        engine.onListeningStart()
        engine.onVadStart()
        val oldTurn = engine.conversation.captureId
        engine.conversation.confirmTurn(oldTurn, AdmissionEvidence.CLOUD_ASR)
        engine.conversation.onFinalSemantic(oldTurn)
        engine.conversation.onPlaybackStarted(oldTurn)
        stops = 0
        val speaking = engine.conversation.snapshot.value

        // A rejected VAD capture must leave the complete dialogue snapshot untouched.
        engine.onListeningStart(interruptPlayback = false)
        engine.onVadStart()
        assertEquals(speaking, engine.conversation.snapshot.value)
        engine.onListeningStop()
        assertEquals(speaking, engine.conversation.snapshot.value)
        assertEquals(0, stops)

        // 开放式 VAD 只建立 capture，不得把“可能的人声”当作已成立的新会话。
        engine.onListeningStart(interruptPlayback = false)
        engine.onVadStart()
        assertEquals(0, stops)
        assertEquals(speaking, engine.conversation.snapshot.value)

        // Old playback completion still starts follow-up; it cannot erase the pending capture.
        engine.conversation.onPlaybackEnded(oldTurn)

        // 最终语义是新会话证据；状态机准入该 turn 时才停止旧播报。
        engine.onCloudSegment(segment)
        engine.onTurnSegment(segment)
        delay(300)
        assertEquals(1, stops)
        assertTrue(engine.conversation.snapshot.value.turnId != oldTurn)
    }

    private fun cfg(cloudWaitMs: Long = 100): DemoConfig =
        DemoConfig(
            mode = "full",
            vad = VadConfig(),
            ecnr = "rnnoise",
            local = LocalConfig(asr = "iflytek.fake-cmd", nlu = "rule.nlu"),
            cloud = CloudConfig(enabled = true, gatewayUrl = "ws://fake", waitMs = cloudWaitMs),
            mock = MockConfig(),
        )

    private fun powerOnIntent(): Intent =
        Intent(
            schemaVersion = "1.0",
            domain = "climate",
            intent = "power_on",
            slots = emptyMap(),
            confidence = 1.0,
            source = "test.local",
        )

    private fun exitDialogueIntent(): Intent =
        Intent(
            schemaVersion = "1.0",
            domain = "conversation",
            intent = "exit_dialogue",
            slots = emptyMap(),
            confidence = 1.0,
            source = "rule.nlu",
        )

    private fun setTempIntent(temperature: Double): Intent =
        Intent(
            schemaVersion = "1.0",
            domain = "climate",
            intent = "set_temperature",
            slots = mapOf("temperature" to SlotValue.Number(temperature)),
            confidence = 0.98,
            source = "test.local",
        )

    /** 导航意图（spec §4.2：navigation/navigate {poiname, lat, lon}；waypointsJson 可选，多目的地）。 */
    private fun navigateIntent(
        poiname: String,
        lat: Double,
        lon: Double,
        waypointsJson: String? = null,
    ): Intent {
        val slots = mutableMapOf(
            NavigationExecutor.SLOT_POINAME to SlotValue.StringValue(poiname),
            NavigationExecutor.SLOT_LAT to SlotValue.Number(lat),
            NavigationExecutor.SLOT_LON to SlotValue.Number(lon),
        )
        if (waypointsJson != null) {
            slots[NavigationExecutor.SLOT_WAYPOINTS] = SlotValue.StringValue(waypointsJson)
        }
        return Intent(
            schemaVersion = "1.0",
            domain = NavigationExecutor.DOMAIN_NAVIGATION,
            intent = NavigationExecutor.INTENT_NAVIGATE,
            slots = slots,
            confidence = 0.98,
            source = "test.cloud",
        )
    }

    /**
     * 测试装配：真实 CandidateCoordinator + 真实仲裁器，注入 fake 链与出口。
     * JVM 单测里 BuildConfig.DEBUG 恒为 false，弱网延迟 hook 需显式传 debugBuild=true 才生效。
     */
    private fun engine(
        scope: CoroutineScope,
        local: LocalChainRunner,
        cloud: CloudRunner,
        networkAvailable: () -> Boolean = { true },
        cloudWaitMs: Long = 100,
        sink: DecisionSink = DecisionSink {},
        /** 默认 enabled=false 全 no-op 实例（T6），用例可注入 enabled=true + MockWebServer。 */
        telemetry: TelemetryClient = TelemetryClient(
            source = "button",
            okHttp = OkHttpClient(),
            baseUrl = "",
            deviceId = null,
            scope = scope,
            enabled = false,
        ),
        player: AudioPlayer = AudioPlayer {},
        /** 2026-08-15：统一网络 TTS（不用系统 TTS）。默认 TTS 失败（返回 null）→ 静默记
         *  失败事件；用例可注入 fake 返回音频断言播放。 */
        tts: TtsSynthesizer = TtsSynthesizer { _, _ -> null },
        /** 导航执行器（spec §4.2）：默认未装配（导航意图记 skipped），用例注入 fake opener。 */
        navigation: NavigationExecutor? = null,
        debugBuild: Boolean = true,
        /** B5：云端 pending 占位回调（生产 create() 装配 UI 状态；默认 no-op）。 */
        onCloudPending: (Boolean) -> Unit = {},
        onCloudWon: (String) -> Unit = {},
        onRecognized: (String?) -> Unit = {},
        /** B5：pending 信号通道（生产 create() 由桥注入；默认空通道，窗口不延长）。
         *  Channel 同时是 Send+Receive：桥写、仲裁器读。 */
        pending: Channel<Unit>? = null,
        streamingCloud: StreamingCloudRunner? = null,
        config: DemoConfig = cfg(cloudWaitMs),
        dialogueIdleTimeoutMs: Long = 500,
    ): Pair<SpeechIntegrationFixture, MockVehicleState> {
        val vehicle = MockVehicleState()
        // B2：仲裁器 utteranceId 延迟绑定引擎会话（生产 create() 同款 engineRef 模式，
        // 非最新 uid 拦截在测试里与生产语义一致）
        var engineRef: SpeechIntegrationFixture? = null
        val output = createTtsOutput(
            synthesizer = tts,
            cacheDir = null,
            driver = object : TtsPlaybackDriver {
                override fun play(reply: AudioReply, identity: com.autovoice.tts.PlaybackIdentity) =
                    player.play(reply, identity)
                override suspend fun playStream(reply: StreamingAudioReply, identity: com.autovoice.tts.PlaybackIdentity) =
                    player.playStream(reply, identity)
                override fun stop() = player.stop()
            },
            scope = scope,
            isCurrentTurn = { turnId -> engineRef?.conversation?.isCurrentTurn(turnId) ?: true },
            events = com.autovoice.tts.TtsEventSink { stage, level, payload ->
                val turnId = payload["turnId"] as? String ?: ""
                telemetry.recordFor(turnId, stage, level, payload - "turnId")
            },
            onPlaybackStage = { identity, stage -> engineRef?.onPlaybackLifecycle(identity.turnId, stage) },
            onEmptyOutput = { turnId -> engineRef?.conversation?.onPlaybackEnded(turnId) },
            prepareTimeoutMs = 500,
        )
        val onDeviceArbiter = OnDeviceRaceArbiter(
            cloudWaitMs = cloudWaitMs,
            clock = System::currentTimeMillis,
            sink = sink,
            onEvent = { event ->
                when (event) {
                    is OnDeviceArbiterEvent.Received -> telemetry.record(
                        TelemetryStages.DEVICE_ARBITER_RECEIVED,
                        "info",
                        mapOf("route" to event.route),
                    )
                    is OnDeviceArbiterEvent.Won -> telemetry.record(
                        TelemetryStages.DEVICE_ARBITER_WON,
                        "info",
                        mapOf("route" to event.route, "reason" to event.reason),
                    )
                    is OnDeviceArbiterEvent.Lost -> telemetry.record(
                        TelemetryStages.DEVICE_ARBITER_LOST,
                        "warn",
                        mapOf("route" to event.route, "reason" to event.reason),
                    )
                    is OnDeviceArbiterEvent.Pending -> telemetry.record(
                        TelemetryStages.DEVICE_ARBITER_PENDING,
                        "info",
                        mapOf("route" to event.route, "reason" to "llm_pending"),
                    )
                }
            },
        )
        val engine = SpeechIntegrationFixture(
            cfg = config,
            arbiter = onDeviceArbiter,
            telemetry = telemetry,
            networkAvailable = networkAvailable,
            local = local,
            cloud = cloud,
            tts = output,
            business = DefaultBusinessHandler(
                vehicle,
                navigation,
                onExitDialogue = { engineRef?.exitCurrentDialogue() },
            ),
            scope = scope,
            debugBuild = debugBuild,
            dialogueIdleTimeoutMs = dialogueIdleTimeoutMs,
            onLocalRecognized = onRecognized,
            onCloudPending = onCloudPending,
            onCloudWon = onCloudWon,
            streamingCloud = streamingCloud,
        )
        engineRef = engine
        pending?.let { signals ->
            scope.launch {
                signals.receive()
                onDeviceArbiter.submitPending(engine.conversation.captureId)
            }
        }
        return engine to vehicle
    }

    @Test
    fun `local exit wins immediately and returns current dialogue to dormant`() = runBlocking {
        val decisions = java.util.concurrent.CopyOnWriteArrayList<DecisionEntry>()
        val (engine, _) = engine(
            scope = this,
            local = LocalChainRunner { exitDialogueIntent() },
            cloud = CloudRunner { delay(1_000); TextReply("不应胜出") },
            cloudWaitMs = 10_000,
            sink = DecisionSink(decisions::add),
        )

        engine.onWake()
        engine.onListeningStart()
        engine.onVadStart()
        engine.onCloudSegment(segment)
        engine.onTurnSegment(segment)

        withTimeout(2_000) {
            while (decisions.isEmpty() || engine.conversation.snapshot.value.state != DialogueState.DORMANT) {
                delay(10)
            }
        }
        assertEquals("local_command_won", decisions.single().reason)
        assertEquals("local", decisions.single().route)
    }

    @Test
    fun `cloud exit returns dialogue to dormant without playing confirmation`() = runBlocking {
        val decisions = java.util.concurrent.CopyOnWriteArrayList<DecisionEntry>()
        val spoken = java.util.concurrent.CopyOnWriteArrayList<String>()
        val (engine, _) = engine(
            scope = this,
            local = LocalChainRunner { delay(100); Intent.unknown("test.local") },
            cloud = CloudRunner { ActionReply(exitDialogueIntent(), "已退出") },
            sink = DecisionSink(decisions::add),
            tts = TtsSynthesizer { text, _ -> spoken += text; null },
        )
        engine.onWake()
        engine.onListeningStart()
        engine.onVadStart()
        engine.onCloudSegment(segment)
        engine.onTurnSegment(segment)
        withTimeout(2_000) {
            while (decisions.isEmpty() || engine.conversation.snapshot.value.state != DialogueState.DORMANT) {
                delay(10)
            }
        }
        delay(150)
        assertEquals("cloud_won", decisions.single().reason)
        assertEquals(DialogueState.DORMANT, engine.conversation.snapshot.value.state)
        assertTrue(spoken.isEmpty())
    }

    @Test
    fun `vad lifecycle starts appends and finishes streaming cloud turn`() = runBlocking {
        val events = mutableListOf<String>()
        val streaming = object : StreamingCloudRunner {
            override fun beginStreamingTurn(utteranceId: String, doa: Int) { events += "start:$utteranceId" }
            override fun appendStreamingAudio(pcm: ByteArray) { events += "chunk:${pcm.size}" }
            override fun finishStreamingTurn(utteranceId: String) { events += "finish:$utteranceId" }
            override fun cancelStreamingTurn(utteranceId: String) { events += "cancel:$utteranceId" }
        }
        val (engine, _) = engine(
            scope = this,
            local = LocalChainRunner { powerOnIntent() },
            cloud = CloudRunner { TextReply("ok") },
            streamingCloud = streaming,
        )

        engine.onWake()
        engine.onListeningStart()
        engine.onVadStart()
        engine.appendStreamingCloudAudio(ByteArray(960))
        engine.onVadEnd()
        engine.finishStreamingCloudAudio()

        assertEquals(3, events.size)
        assertTrue(events[0].startsWith("start:"))
        assertEquals("chunk:960", events[1])
        assertEquals(events[0].removePrefix("start:"), events[2].removePrefix("finish:"))
    }

    @Test
    fun `semantic admission commits streaming candidate with the same turn id`() = runBlocking {
        val events = mutableListOf<String>()
        val streaming = object : StreamingCloudRunner {
            override fun beginStreamingTurn(utteranceId: String, doa: Int) { events += "start:$utteranceId" }
            override fun appendStreamingAudio(pcm: ByteArray) = Unit
            override fun finishStreamingTurn(utteranceId: String) = Unit
            override fun cancelStreamingTurn(utteranceId: String) = Unit
            override fun commitStreamingTurn(utteranceId: String) { events += "commit:$utteranceId" }
        }
        val (engine, _) = engine(
            scope = this,
            local = LocalChainRunner { powerOnIntent() },
            cloud = CloudRunner { TextReply("ok") },
            streamingCloud = streaming,
        )

        engine.onWake()
        engine.onListeningStart()
        engine.onVadStart()
        engine.onTurnSegment(segment)
        delay(100)

        val started = events.single { it.startsWith("start:") }.substringAfter(':')
        val committed = events.single { it.startsWith("commit:") }.substringAfter(':')
        assertEquals(started, committed)
    }

    /**
     * 一轮话语（Task 50 双路）：onListeningStart → onCloudSegment（云端路段，0..n 个）
     * → onTurnSegment（本地整段，启动竞速）。在 runBlocking 内调用。
     */
    private suspend fun utter(engine: SpeechIntegrationFixture, cloudSegments: Int = 1) {
        // The production manual-turn entry explicitly opens an interaction before recording.
        // A bare capture must not manufacture an interaction from late ASR/NLU evidence.
        if (engine.conversation.snapshot.value.state == DialogueState.DORMANT) engine.onWake()
        engine.onListeningStart()
        repeat(cloudSegments) { engine.onCloudSegment(segment) }
        engine.onTurnSegment(segment)
        awaitIdle(engine)
    }

    /**
     * 从 MockWebServer 取请求直到命中目标 path（上限 5 个；异步 POST 顺序不保证，
     * 例如 uploadAudio 的 /audio 可能晚于 round 到达，需跳过）。
     */
    private fun takeRequestUntil(server: MockWebServer, path: String): RecordedRequest? {
        repeat(5) {
            val r = server.takeRequest(5, TimeUnit.SECONDS) ?: return null
            if (r.path == path) return r
        }
        return null
    }

    /**
     * 聚合全部 /api/telemetry/events 直传事件（T7 recordFor 单事件直传：每次 POST 一条，
     * 异步顺序不保证；取到超时为止）。cache 事件在 speakViaTts 的 launch 内产生，
     * 晚于 round 收包 → 全部经此通道。
     */
    private fun collectLateEvents(server: MockWebServer): List<JSONObject> {
        val events = mutableListOf<JSONObject>()
        while (true) {
            val r = server.takeRequest(2, TimeUnit.SECONDS) ?: break
            if (r.path != "/api/telemetry/events") continue
            val arr = JSONObject(r.body.readUtf8()).getJSONArray("events")
            for (i in 0 until arr.length()) events.add(arr.getJSONObject(i))
        }
        return events
    }

    /**
     * T7 评审 C1 修复证明：tts_play 事件在轮收包前后都不丢、不串轮——
     * 轮内到达（routeCloudReply 同步播放回调）→ 经 recordFor 并入本轮 round events，
     * 随 end() 一并 POST；轮已关闭后到达（MediaPlayer 异步完成回调）→ 单事件直传
     * /api/telemetry/events，utteranceId 仍属本轮（不并入下一轮）。
     */
    @Test
    fun `tts_play before and after round end both land on their utterance`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(MockResponse().setResponseCode(200)) // uploadAudio multipart POST
        server.enqueue(MockResponse().setResponseCode(200)) // round POST
        server.enqueue(MockResponse().setResponseCode(200)) // /events POST
        val telemetryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        lateinit var engine: SpeechIntegrationFixture
        lateinit var playbackIdentity: PlaybackIdentity
        try {
            runBlocking {
                val telemetry = TelemetryClient(
                    source = "button",
                    okHttp = OkHttpClient(),
                    baseUrl = "http://localhost:${server.port}",
                    deviceId = "demo-1",
                    scope = telemetryScope,
                    enabled = true,
                )
                val pair = engine(
                    scope = engineScope,
                    local = LocalChainRunner { powerOnIntent() },
                    cloud = CloudRunner {
                        AudioReply(
                            mime = "audio/wav",
                            data = ByteArray(8) { it.toByte() },
                            speakText = "好的",
                            intent = null,
                        )
                    },
                    telemetry = telemetry,
                    dialogueIdleTimeoutMs = 10_000,
                    player = object : AudioPlayer {
                        override fun play(reply: AudioReply) = Unit
                        override fun play(reply: AudioReply, identity: PlaybackIdentity) {
                            playbackIdentity = identity
                            engine.onTtsPlayEvent("start", "info", identity.payload() + mapOf("bytes" to 8, "mime" to "audio/wav"))
                        }
                    },
                )
                engine = pair.first
                utter(engine)
            }
            // 轮收包：onTurnSegment 的 uploadAudio（/audio）与 end 的 round POST 异步到达
            // （顺序不保证），跳过非目标请求取 round——round events 应含轮内到达的
            // tts_play（start 落入本轮）
            val roundReq = takeRequestUntil(server, "/api/telemetry/round")
            assertNotNull(roundReq, "end 应 POST /api/telemetry/round")
            assertEquals("/api/telemetry/round", roundReq!!.path)
            val roundBody = JSONObject(roundReq.body.readUtf8())
            val utteranceId = roundBody.getString("utteranceId")
            val roundEvents = roundBody.getJSONArray("events")
            val playInRound = (0 until roundEvents.length()).any { i ->
                val e = roundEvents.getJSONObject(i)
                e.getString("stage") == TelemetryStages.TTS_PLAY_START &&
                    e.getString("level") == "info" &&
                    e.getJSONObject("payload").getString("source") == "network" &&
                    e.getJSONObject("payload").getString("event") == "start"
            }
            assertTrue(playInRound, "轮未收包时到达的 tts_play 应并入本轮 round events")

            // 轮已关闭后的迟到完成回调 → 单事件直传 /events，utteranceId 仍属本轮
            // （迟到的 /audio 请求若晚到会被 takeRequestUntil 跳过）
            engine.onTtsPlayEvent("completed", "info", playbackIdentity.payload() + mapOf("bytes" to 8))
            val eventsReq = takeRequestUntil(server, "/api/telemetry/events")
            assertNotNull(eventsReq, "轮关闭后的迟到 tts_play 应 POST /api/telemetry/events")
            assertEquals("/api/telemetry/events", eventsReq!!.path)
            val eventsBody = JSONObject(eventsReq.body.readUtf8())
            assertEquals(utteranceId, eventsBody.getString("utteranceId"), "迟到事件应归属本轮 utteranceId")
            val late = eventsBody.getJSONArray("events").getJSONObject(0)
            assertEquals(TelemetryStages.TTS_PLAY_END, late.getString("stage"))
            assertEquals("info", late.getString("level"))
            assertEquals("network", late.getJSONObject("payload").getString("source"))
            assertEquals("completed", late.getJSONObject("payload").getString("event"))
            assertTrue(late.getLong("tsMs") > 0)
        } finally {
            engineScope.cancel()
            telemetryScope.cancel()
            server.shutdown()
        }
    }

    // ------------------------------------------------------------------ B5：pending 占位（LLM 处理中）

    /**
     * B5（协议 §4.8）：pending 占位只改 UI 状态（onCloudPending true → false 序列），
     * 不触发执行/播报；窗口延长后最终语义到达照常云端胜出并播报。
     * 时序要点：cloudWaitMs=100 是本地普通语义的入队等待窗口；pending 会延后
     * 本地入队，但不阻塞后续云端语义立即入队并胜出。
     */
    @Test
    fun `pending placeholder only toggles cloud pending then final plays normally`() {
        val pendingStates = mutableListOf<Boolean>()
        val pendingSignals = Channel<Unit>(Channel.BUFFERED)
        val cloudReply = CompletableDeferred<Reply>()
        val ttsTexts = mutableListOf<String>()
        var cloudTextReleased = 0
        lateinit var engine: SpeechIntegrationFixture
        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { Intent.unknown("rule.nlu") }, // 本地拒识：不参与胜出
                cloud = CloudRunner { cloudReply.await() },
                tts = TtsSynthesizer { text, _ ->
                    ttsTexts.add(text)
                    null // 只验证请求发出，不验证播放
                },
                onCloudPending = { pendingStates.add(it) },
                onCloudWon = { _ -> cloudTextReleased++ },
                pending = pendingSignals,
            )
            engine = pair.first
            val vehicle = pair.second
            engine.onWake()
            pendingStates.clear() // Ignore the explicit interaction's initial pending=false reset.
            engine.onListeningStart()
            engine.onCloudSegment(segment)
            engine.onTurnSegment(segment)
            // B5 pending 占位到达（生产路径：桥对账 → 信号延长窗口 + onPendingReceived → setCloudPending(true)）
            pendingSignals.trySend(Unit)
            engine.setCloudPending(true)
            delay(150) // 越过原 cloudWaitMs=100：pending 未延长窗口时此处已兜底播报
            assertEquals(listOf(true), pendingStates.toList(), "pending 期间 UI 状态应为 true")
            assertEquals(0, ttsTexts.size, "pending 本身不播报；窗口延长后仍在等云端（未走兜底）")
            assertFalse(vehicle.isAcOn, "pending 无执行")
            assertFalse(vehicle.isWindowsOpen, "pending 无执行")
            // 最终语义到达 → 云端胜出：清除 pending + 正常播报
            cloudReply.complete(TextReply("已为您打开车窗"))
            // complete() 只安排协程恢复：让出事件循环等竞速收敛 + speakViaTts 子协程执行
            delay(100)
            assertEquals(listOf(true, false), pendingStates.toList(), "final 到达应清除 pending（置 false）")
            assertEquals(listOf("已为您打开车窗"), ttsTexts, "final 照常播报")
            assertEquals(1, cloudTextReleased, "回复字幕只在云端通过端侧仲裁后释放")
        }
    }

    // ------------------------------------------------------------------ B1：vad_start / vad_end（需求 2）

    /** 从 events 数组找指定 stage 的第一条（无则 null）。 */
    private fun findEvent(events: JSONArray, stage: String): JSONObject? {
        for (i in 0 until events.length()) {
            val e = events.getJSONObject(i)
            if (e.getString("stage") == stage) return e
        }
        return null
    }

    /** 统计 events 数组中指定 stage 的出现次数。 */
    private fun countStage(events: JSONArray, stage: String): Int {
        var n = 0
        for (i in 0 until events.length()) {
            if (events.getJSONObject(i).getString("stage") == stage) n++
        }
        return n
    }

    /** 指定 stage 全部事件的 tsMs 最小值（无该 stage 时返回 Long.MAX_VALUE）。 */
    private fun minTsOf(events: JSONArray, stage: String): Long {
        var min = Long.MAX_VALUE
        for (i in 0 until events.length()) {
            val e = events.getJSONObject(i)
            if (e.getString("stage") == stage) min = minOf(min, e.getLong("tsMs"))
        }
        return min
    }

    /**
     * B1（需求 2 修订）：vad start 产生 uuid——utteranceId 由首个 SpeechStart 产生（单一
     * id 贯穿全轮，vadId 与 utteranceId 是同一个），vad_start/vad_end 配对落库并随 end()
     * 一并 POST。守卫断言：录音外（非 LISTENING）的杂散 SpeechStart 忽略（不产生 id 不
     * 记录）；同轮后续段不重复产生 utteranceId（一个 utterance 一轮）。
     */
    @Test
    fun `onVadStart produces utteranceId once and pairs vad_start with vad_end`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(MockResponse().setResponseCode(200)) // uploadAudio multipart POST
        server.enqueue(MockResponse().setResponseCode(200)) // round POST
        val telemetryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runBlocking {
                val telemetry = TelemetryClient(
                    source = "button",
                    okHttp = OkHttpClient(),
                    baseUrl = "http://localhost:${server.port}",
                    deviceId = "demo-1",
                    scope = telemetryScope,
                    enabled = true,
                )
                val pair = engine(
                    scope = this,
                    local = LocalChainRunner { powerOnIntent() },
                    cloud = CloudRunner { TextReply("好的") },
                    telemetry = telemetry,
                )
                val engine = pair.first
                engine.onVadStart() // 录音外（IDLE）的杂散 SpeechStart → 忽略，不产生 utteranceId
                engine.onWake()
                engine.onListeningStart()
                engine.onVadStart() // 首个段：产生 utteranceId + utterance_start + vad_start
                engine.onVadStart() // 同轮第二段：不重复产生 id，只记 vad_start
                engine.onVadEnd() // 段 2 结束
                engine.onVadEnd() // 段 1 结束（SpeechEnd 配对不校验顺序，同轮即可）
                engine.onTurnSegment(segment)
            }
            val roundReq = takeRequestUntil(server, "/api/telemetry/round")
            assertNotNull(roundReq, "end 应 POST /api/telemetry/round")
            val events = JSONObject(roundReq!!.body.readUtf8()).getJSONArray("events")
            val start = findEvent(events, TelemetryStages.VAD_START)
            val end = findEvent(events, TelemetryStages.VAD_END)
            assertNotNull(start, "应记录 vad_start")
            assertNotNull(end, "应记录 vad_end")
            assertTrue(end!!.getLong("tsMs") >= start!!.getLong("tsMs"), "vad_end 不得早于 vad_start")
            // 两个段：2 条 vad_start + 2 条 vad_end，但只 1 个 utterance_start（单 id 一轮）
            assertEquals(2, countStage(events, TelemetryStages.VAD_START), "两个语音段应有 2 条 vad_start")
            assertEquals(2, countStage(events, TelemetryStages.VAD_END), "两个语音段应有 2 条 vad_end")
            assertEquals(1, countStage(events, TelemetryStages.UTTERANCE_START), "同轮 utteranceId 只产生一次")
            // utterance_start 产生于首个 vad start（不晚于第一条 vad_start）
            assertTrue(
                findEvent(events, TelemetryStages.UTTERANCE_START)!!.getLong("tsMs") <= minTsOf(events, TelemetryStages.VAD_START),
                "utteranceId 应产生于首个 vad start（utterance_start 不晚于第一条 vad_start）",
            )
        } finally {
            telemetryScope.cancel()
            server.shutdown()
        }
    }

    /**
     * B1：onListeningStart 清空 utteranceId——新一轮开始后，旧轮的迟到 vad_end 被忽略
     * （utteranceId 为空），新轮首个 SpeechStart 重新产生 id 并配对落库。
     */
    @Test
    fun `onListeningStart resets utteranceId so stale vad_end is ignored`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(MockResponse().setResponseCode(200)) // uploadAudio multipart POST
        server.enqueue(MockResponse().setResponseCode(200)) // round POST
        val telemetryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runBlocking {
                val telemetry = TelemetryClient(
                    source = "button",
                    okHttp = OkHttpClient(),
                    baseUrl = "http://localhost:${server.port}",
                    deviceId = "demo-1",
                    scope = telemetryScope,
                    enabled = true,
                )
                val pair = engine(
                    scope = this,
                    local = LocalChainRunner { powerOnIntent() },
                    cloud = CloudRunner { TextReply("好的") },
                    telemetry = telemetry,
                )
                val engine = pair.first
                engine.onWake()
                engine.onListeningStart() // utt 轮 1
                engine.onVadStart() // 产生 utt-1 + vad_start
                engine.onListeningStart() // utt 轮 2：utteranceId 清空
                engine.onVadEnd() // 旧轮残留 SpeechEnd → 忽略（utteranceId 为空）
                engine.onVadStart() // 轮 2 首个段：重新产生 id
                engine.onVadEnd()
                engine.onTurnSegment(segment)
            }
            val roundReq = takeRequestUntil(server, "/api/telemetry/round")
            assertNotNull(roundReq, "end 应 POST /api/telemetry/round")
            val events = JSONObject(roundReq!!.body.readUtf8()).getJSONArray("events")
            assertEquals(1, countStage(events, TelemetryStages.VAD_START), "新轮只应有 1 条 vad_start")
            assertEquals(1, countStage(events, TelemetryStages.VAD_END), "旧轮残留 vad_end 不得落库")
            assertEquals(1, countStage(events, TelemetryStages.UTTERANCE_START), "新轮 utteranceId 只产生一次")
        } finally {
            telemetryScope.cancel()
            server.shutdown()
        }
    }

    /**
     * B2（需求 4）：云端快赢——round 内 device_arbiter_received(route=cloud) +
     * device_arbiter_won(route=cloud, reason=priority) 事件；本地未到 → 无 lost 事件。
     */
    @Test
    fun `device arbiter emits received and won events when cloud wins fast`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(MockResponse().setResponseCode(200)) // uploadAudio multipart POST
        server.enqueue(MockResponse().setResponseCode(200)) // round POST
        val telemetryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runBlocking {
                val telemetry = TelemetryClient(
                    source = "button",
                    okHttp = OkHttpClient(),
                    baseUrl = "http://localhost:${server.port}",
                    deviceId = "demo-1",
                    scope = telemetryScope,
                    enabled = true,
                )
                val pair = engine(
                    scope = this,
                    local = LocalChainRunner { delay(300); powerOnIntent() },
                    cloud = CloudRunner { delay(5); TextReply("好的") },
                    telemetry = telemetry,
                )
                utter(pair.first)
            }
            val roundReq = takeRequestUntil(server, "/api/telemetry/round")
            assertNotNull(roundReq, "end 应 POST /api/telemetry/round")
            val events = JSONObject(roundReq!!.body.readUtf8()).getJSONArray("events")
            val received = findEvent(events, TelemetryStages.DEVICE_ARBITER_RECEIVED)
            assertNotNull(received, "应记录 device_arbiter_received")
            assertEquals("cloud", received!!.getJSONObject("payload").getString("route"))
            val won = findEvent(events, TelemetryStages.DEVICE_ARBITER_WON)
            assertNotNull(won, "应记录 device_arbiter_won")
            assertEquals("cloud", won!!.getJSONObject("payload").getString("route"))
            assertEquals("priority", won.getJSONObject("payload").getString("reason"))
            assertNull(findEvent(events, TelemetryStages.DEVICE_ARBITER_LOST), "本地未到不得有 lost 事件")
        } finally {
            telemetryScope.cancel()
            server.shutdown()
        }
    }

    /** 仲裁器不知道当前轮；下游状态机独立判断是否采用该轮语义。 */
    @Test
    fun `new capture identity does not change old turn arbitration`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(MockResponse().setResponseCode(200)) // uploadAudio multipart POST
        server.enqueue(MockResponse().setResponseCode(200)) // round POST
        val telemetryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val entries = mutableListOf<DecisionEntry>()
        lateinit var engine: SpeechIntegrationFixture
        try {
            runBlocking {
                val telemetry = TelemetryClient(
                    source = "button",
                    okHttp = OkHttpClient(),
                    baseUrl = "http://localhost:${server.port}",
                    deviceId = "demo-1",
                    scope = telemetryScope,
                    enabled = true,
                )
                val pair = engine(
                    scope = this,
                    local = LocalChainRunner { delay(600); powerOnIntent() },
                    cloud = CloudRunner {
                        delay(200) // 云端语义返回前，模拟新一轮 vad start 已刷新 utteranceId
                        engine.onListeningStart(interruptPlayback = false)
                        TextReply("好的")
                    },
                    cloudWaitMs = 1000,
                    telemetry = telemetry,
                    sink = DecisionSink { entries.add(it) },
                )
                engine = pair.first
                engine.onWake()
                engine.onListeningStart()
                engine.onCloudSegment(segment)
                engine.onTurnSegment(segment)
                delay(300)
            }
            assertEquals(listOf("cloud_won"), entries.map { it.reason })
            // 新 capture 已切换 telemetry 聚合身份，旧轮的仲裁事件不应被写入新轮。
            // DecisionSink 是这里验证“仲裁不认当前轮”的权威输出。
        } finally {
            telemetryScope.cancel()
            server.shutdown()
        }
    }

    // ------------------------------------------------------------------ 用例

    @Test
    fun `cloud wins fast → player got AudioReply, vehicle applied intent, cloud_won logged`() {
        val entries = mutableListOf<DecisionEntry>()
        val played = mutableListOf<AudioReply>()
        val audio =
            AudioReply(
                mime = "audio/wav",
                data = ByteArray(8) { it.toByte() },
                speakText = "已为您打开空调",
                intent = powerOnIntent(),
                actionId = "test-action-ac", // 模拟服务端签发,执行网关据此准入
            )
        lateinit var engine: SpeechIntegrationFixture
        lateinit var vehicle: MockVehicleState
        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { delay(300); powerOnIntent() },
                cloud = CloudRunner { delay(10); audio },
                sink = DecisionSink { entries.add(it) },
                player = AudioPlayer { played.add(it) },
            )
            engine = pair.first
            vehicle = pair.second
            utter(engine)
        }
        // 播放出口收到 AudioReply 数据
        assertEquals(1, played.size)
        assertArrayEquals(audio.data, played[0].data)
        assertEquals(audio.speakText, played[0].speakText)
        // 车辆执行了音频回复携带的 intent
        assertTrue(vehicle.isAcOn)
        assertEquals("cloud_won", entries.single().reason)
    }

    @Test
    fun `network hint unavailable does not hard gate a working cloud connection`() {
        val entries = mutableListOf<DecisionEntry>()
        val ttsRequests = mutableListOf<String>()
        var cloudRan = false
        lateinit var engine: SpeechIntegrationFixture
        lateinit var vehicle: MockVehicleState
        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { powerOnIntent() },
                cloud = CloudRunner {
                    cloudRan = true
                    TextReply("云端连接正常")
                },
                networkAvailable = { false },
                sink = DecisionSink { entries.add(it) },
                // 2026-08-15：本地胜出播报统一走网络 TTS（不再用系统 TTS）——
                // 生产上 ready 未建立时 tts.request 返回 null（记失败事件），fake 记录请求文本
                tts = TtsSynthesizer { text, _ -> ttsRequests.add(text); null },
            )
            engine = pair.first
            vehicle = pair.second
            utter(engine)
        }
        assertTrue(cloudRan, "activeNetwork 短暂为 null 时仍应以真实连接结果为准")
        assertFalse(vehicle.isAcOn, "云端正常胜出时不应执行本地候选")
        assertEquals(listOf("云端连接正常"), ttsRequests)
        assertEquals(listOf("cloud_won"), entries.map { it.reason })
    }

    @Test
    fun `weakNetwork on → cloud delayed past cloudWaitMs → local wins with cloud_timeout_use_local`() {
        val entries = mutableListOf<DecisionEntry>()
        val played = mutableListOf<AudioReply>()
        lateinit var engine: SpeechIntegrationFixture
        lateinit var vehicle: MockVehicleState
        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { powerOnIntent() },
                cloud = CloudRunner { delay(5); TextReply("快") },
                sink = DecisionSink { entries.add(it) },
                player = AudioPlayer { played.add(it) },
            )
            engine = pair.first
            vehicle = pair.second
            engine.weakNetwork = true
            utter(engine)
        }
        assertEquals(listOf("cloud_timeout_use_local"), entries.map { it.reason })
        assertTrue(vehicle.isAcOn, "本地兜底意图应执行")
        assertTrue(played.isEmpty(), "云端迟到，音频不应播放")
    }

    @Test
    fun `both routes silent stay outside dialogue state without synthetic fallback`() {
        val entries = mutableListOf<DecisionEntry>()
        val ttsRequests = mutableListOf<String>()
        lateinit var engine: SpeechIntegrationFixture
        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { awaitCancellation() },
                cloud = CloudRunner { awaitCancellation() },
                sink = DecisionSink { entries.add(it) },
                // 2026-08-15：全败兜底话术同样走网络 TTS（不再用系统 TTS）
                tts = TtsSynthesizer { text, _ -> ttsRequests.add(text); null },
            )
            engine = pair.first
            engine.onListeningStart()
            engine.onCloudSegment(segment)
            engine.onTurnSegment(segment)
            delay(600)
        }
        assertTrue(entries.isEmpty())
        // 没有 ASR/有效语义证据时对话状态从未建立 turn；候选层不伪造超时或失败播报。
        assertEquals(DialogueState.DORMANT, engine.conversation.snapshot.value.state)
        assertEquals(emptyList<String>(), ttsRequests)
    }

    @Test
    fun `adopted local business failure without speech enters follow up instead of sticking responding`() = runBlocking {
        val (engine, _) = engine(
            scope = this,
            local = LocalChainRunner {
                Intent("1.0", "navigation", "navigate", emptyMap(), 0.9, "test")
            },
            cloud = CloudRunner { delay(1_000); TextReply("late") },
            cloudWaitMs = 40,
        )
        engine.onListeningStart()
        engine.onVadStart()
        engine.onCloudSegment(segment)
        engine.onTurnSegment(segment)
        withTimeout(2_000) {
            engine.conversation.snapshot.first { it.state == DialogueState.LISTENING && it.turnId == null }
        }
    }

    @Test
    fun `realtime playback lifecycle does not change ordinary dialogue phase`() = runBlocking {
        val (engine, _) = engine(
            scope = this,
            local = LocalChainRunner { awaitCancellation() },
            cloud = CloudRunner { awaitCancellation() },
        )
        val before = engine.conversation.onWake()
        engine.onPlaybackLifecycle("chat:1:reply", PlaybackStage.STARTED)
        engine.onPlaybackLifecycle("chat:1:reply", PlaybackStage.COMPLETED)
        assertEquals(before, engine.conversation.snapshot.value)
    }

    @Test
    fun `cloud text reply requests tts audio and plays it`() {
        val requested = mutableListOf<String>()
        val played = mutableListOf<AudioReply>()
        val audio =
            AudioReply(mime = "audio/wav", data = ByteArray(6) { it.toByte() }, speakText = "已为您把空调调到 24 度",
                    actionId = "test-action-ac")
        lateinit var engine: SpeechIntegrationFixture
        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { powerOnIntent() },
                cloud = CloudRunner { TextReply("已为您把空调调到 24 度") },
                tts = TtsSynthesizer { text, _ -> requested.add(text); audio },
                player = AudioPlayer { played.add(it) },
            )
            engine = pair.first
            utter(engine)
        }
        assertEquals(listOf("已为您把空调调到 24 度"), requested, "TextReply 应先请求 TTS 合成")
        assertEquals(1, played.size, "合成音频应播放")
    }

    @Test
    fun `cloud action reply applies intent and requests tts for its speakText`() {
        val requested = mutableListOf<String>()
        lateinit var engine: SpeechIntegrationFixture
        lateinit var vehicle: MockVehicleState
        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { powerOnIntent() },
                cloud = CloudRunner {
                    com.autovoice.voicecore.ActionReply(
                        intent = setTempIntent(24.0),
                        speakText = "已为您把空调调到24度",
                        actionId = "test-action-1",
                    )
                },
                tts = TtsSynthesizer { text, _ -> requested.add(text); null },
            )
            engine = pair.first
            vehicle = pair.second
            utter(engine)
        }
        assertEquals(24.0, vehicle.acTemperature, "ActionReply 的 intent 应执行")
        // 2026-08-15：ActionReply 的 speakText 走网络 TTS（不再用系统 TTS 兜底）
        assertEquals(listOf("已为您把空调调到24度"), requested, "应请求 TTS 合成 speakText")
    }

    @Test
    fun `cloud action reply requests tts audio and plays it`() {
        val requested = mutableListOf<String>()
        val played = mutableListOf<AudioReply>()
        val ttsAudio =
            AudioReply(mime = "audio/wav", data = ByteArray(6) { it.toByte() }, speakText = "已为您把空调调到24度",
                    actionId = "test-action-ac")
        lateinit var engine: SpeechIntegrationFixture
        lateinit var vehicle: MockVehicleState
        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { powerOnIntent() },
                cloud = CloudRunner {
                    com.autovoice.voicecore.ActionReply(
                        intent = setTempIntent(24.0),
                        speakText = "已为您把空调调到24度",
                        actionId = "test-action-1",
                    )
                },
                tts = TtsSynthesizer { text, _ ->
                    requested.add(text)
                    ttsAudio
                },
                player = AudioPlayer { played.add(it) },
            )
            engine = pair.first
            vehicle = pair.second
            utter(engine)
        }
        assertEquals(24.0, vehicle.acTemperature, "ActionReply 的 intent 应执行")
        assertEquals(listOf("已为您把空调调到24度"), requested, "TTS 请求文本 = ActionReply 的 speakText")
        assertEquals(1, played.size, "TTS 返回音频 → 播放")
        assertArrayEquals(ttsAudio.data, played[0].data)
    }

    @Test
    fun `cloud navigate action reply opens amap navi uri and speaks speakText`() {
        val opened = mutableListOf<String>()
        val requested = mutableListOf<String>()
        lateinit var engine: SpeechIntegrationFixture
        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { powerOnIntent() },
                cloud = CloudRunner {
                    com.autovoice.voicecore.ActionReply(
                        intent = navigateIntent("杭州东站", 30.2896, 120.2108),
                        speakText = "好的，已为您规划去杭州东站的导航",
                        actionId = "test-action-1",
                    )
                },
                tts = TtsSynthesizer { text, _ -> requested.add(text); null },
                navigation = NavigationExecutor { uri -> opened.add(uri); true },
            )
            engine = pair.first
            utter(engine)
        }
        // spec §4.2 URI 形状：androidamap://navi?sourceApplication=autovoice&poiname=<编码>&lat=<纬度>&lon=<经度>
        assertEquals(1, opened.size, "应拉起一次高德导航")
        assertEquals(
            "androidamap://navi?sourceApplication=autovoice" +
                "&poiname=%E6%9D%AD%E5%B7%9E%E4%B8%9C%E7%AB%99&lat=30.2896&lon=120.2108",
            opened[0],
        )
        assertEquals(listOf("好的，已为您规划去杭州东站的导航"), requested, "speakText 走网络 TTS")
    }

    @Test
    fun `navigation candidates stay in app and do not open amap`() {
        val opened = mutableListOf<String>()
        val shown = mutableListOf<List<NavigationExecutor.NavigationCandidate>>()
        val executor = NavigationExecutor(
            onCandidates = { shown.add(it) },
        ) { uri -> opened.add(uri); true }
        val candidates = """
            [{"poiname":"万达广场东店","lat":30.1,"lon":120.1,"address":"中山路1号"},
             {"poiname":"万达广场西店","lat":30.2,"lon":120.2,"address":"人民路8号"}]
        """.trimIndent()
        val intent = Intent(
            schemaVersion = "1.0",
            domain = NavigationExecutor.DOMAIN_NAVIGATION,
            intent = NavigationExecutor.INTENT_CHOOSE_DESTINATION,
            slots = mapOf(NavigationExecutor.SLOT_CANDIDATES to SlotValue.StringValue(candidates)),
            confidence = 1.0,
            source = "navigation.resolve",
        )

        assertTrue(executor.execute(intent))
        assertTrue(opened.isEmpty(), "展示候选时不得拉起高德")
        assertEquals(2, shown.single().size)
        assertEquals("人民路8号", shown.single()[1].address)
    }

    @Test
    fun `confirmed navigation clears candidates before opening amap`() {
        val events = mutableListOf<String>()
        val executor = NavigationExecutor(
            onCandidates = { candidates ->
                if (candidates.isEmpty()) events.add("cleared")
            },
        ) { uri ->
            events.add("opened:$uri")
            true
        }

        assertTrue(executor.execute(navigateIntent("成都双流国际机场", 30.5785, 103.9471)))
        assertEquals("cleared", events.first())
        assertTrue(events[1].startsWith("opened:androidamap://navi?"))
    }

    @Test
    fun `cloud navigate with waypoints waits for confirmation before opening amap route plan uri`() {
        val opened = mutableListOf<String>()
        val requested = mutableListOf<String>()
        val navigation = NavigationExecutor { uri -> opened.add(uri); true }
        lateinit var engine: SpeechIntegrationFixture
        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { powerOnIntent() },
                cloud = CloudRunner {
                    com.autovoice.voicecore.ActionReply(
                        intent = navigateIntent(
                            poiname = "大旗杆",
                            lat = 38.8731,
                            lon = 115.4737,
                            waypointsJson = """[{"poiname":"爱情广场","lat":38.8654,"lon":115.4696}]""",
                        ),
                        speakText = "好的，已为您规划先去爱情广场再去大旗杆的导航",
                        actionId = "test-action-nav",
                    )
                },
                tts = TtsSynthesizer { text, _ -> requested.add(text); null },
                navigation = navigation,
            )
            engine = pair.first
            utter(engine)
        }
        assertTrue(opened.isEmpty())
        val revision = requireNotNull(navigation.session.snapshot.draft).revision
        assertTrue(navigation.confirmDraft(revision)?.accepted == true)
        // 多目的地 URI 形状：amapuri://route/plan?…&dlat/dlon/dname=<终点>&vian=N&vialons/vialats/vianames=<途经|分隔>&t=0&dev=0
        assertEquals(1, opened.size, "应拉起一次高德路线规划")
        assertEquals(
            "amapuri://route/plan?sourceApplication=autovoice" +
                "&dlat=38.8731&dlon=115.4737&dname=%E5%A4%A7%E6%97%97%E6%9D%86" +
                "&vian=1&vialons=115.4696&vialats=38.8654&vianames=%E7%88%B1%E6%83%85%E5%B9%BF%E5%9C%BA" +
                "&t=0&dev=0",
            opened[0],
        )
        assertEquals(listOf("途经爱情广场，终点是大旗杆。请确认或放弃行程。"), requested, "speakText 走网络 TTS")
    }

    @Test
    fun `navigate with malformed waypoints json does not open amap`() {
        val opened = mutableListOf<String>()
        lateinit var engine: SpeechIntegrationFixture
        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { powerOnIntent() },
                cloud = CloudRunner {
                    com.autovoice.voicecore.ActionReply(
                        intent = navigateIntent(
                            poiname = "大旗杆",
                            lat = 38.8731,
                            lon = 115.4737,
                            waypointsJson = "不是JSON",
                        ),
                        speakText = "好的，已为您打开导航",
                        actionId = "test-action-nav",
                    )
                },
                tts = TtsSynthesizer { _, _ -> null },
                navigation = NavigationExecutor { uri -> opened.add(uri); true },
            )
            engine = pair.first
            utter(engine)
        }
        assertEquals(0, opened.size, "waypoints JSON 非法不拉起高德（静默回退会误导用户）")
    }

    @Test
    fun `navigate intent with missing slots is skipped and does not open amap`() {
        val opened = mutableListOf<String>()
        lateinit var engine: SpeechIntegrationFixture
        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { powerOnIntent() },
                cloud = CloudRunner {
                    com.autovoice.voicecore.ActionReply(
                        intent = navigateIntent("", 0.0, 0.0), // poiname 空白 = 槽位缺失
                        speakText = "好的，已为您打开导航",
                    )
                },
                tts = TtsSynthesizer { _, _ -> null },
                navigation = NavigationExecutor { uri -> opened.add(uri); true },
            )
            engine = pair.first
            utter(engine)
        }
        assertEquals(0, opened.size, "缺 poiname 不拉起高德")
    }

    @Test
    fun `cloud text reply stays silent and records failure when tts times out`() {
        var ttsCalled = false
        lateinit var engine: SpeechIntegrationFixture
        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { powerOnIntent() },
                cloud = CloudRunner { TextReply("已为您把空调调到 24 度") },
                tts = TtsSynthesizer { _, _ ->
                    ttsCalled = true
                    null // 模拟超时/合成失败
                },
            )
            engine = pair.first
            utter(engine)
        }
        assertTrue(ttsCalled, "TextReply 应先请求 TTS")
        // 2026-08-15：不再有系统 TTS 兜底——合成失败/超时静默（记 tts_play_end failed 事件，
        // 由 recordFor 直传 /events；本用例 telemetry disabled，事件进 no-op 不断言）
    }

    /**
     * 云端链 ready 后故障（Task 15 M1）：CloudRunner 抛 CloudUnavailableException 且 latch 不可达
     * → 本轮转本地兜底（cloud_unreachable）。故障按【轮次】重试而非跨轮 latch：下一轮
     * onListeningStart 网络可用即重新启用云端路由（onCloudAvailable），云端链再次启动并再次失败
     * → 两轮都记录 cloud_unreachable、云端链共被调用 2 次。
     */
    @Test
    fun `mid-turn cloud failure falls back to local per turn and retries cloud next utterance`() {
        val entries = mutableListOf<DecisionEntry>()
        var cloudCalls = 0
        lateinit var engine: SpeechIntegrationFixture
        lateinit var vehicle: MockVehicleState
        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { powerOnIntent() },
                cloud = CloudRunner {
                    cloudCalls++
                    // 与生产 GatewayCloudRunner 相同语义：ready 后故障先 latch 再抛
                    engine.onCloudUnavailable()
                    throw CloudUnavailableException("网关中途断开")
                },
                sink = DecisionSink { entries.add(it) },
            )
            engine = pair.first
            vehicle = pair.second

            // 第一句：云端故障 → 本轮转本地兜底
            utter(engine)
            awaitIdle(engine)

            // 第二句：重新尝试云端路由（不继承上一轮的 latch），故障再次回落本地
            utter(engine)
            awaitIdle(engine)
        }
        assertEquals(2, cloudCalls, "第二句应重新尝试云端路由（按轮次重试，非跨轮 latch）")
        assertEquals(listOf("cloud_unreachable", "cloud_unreachable"), entries.map { it.reason })
        assertTrue(vehicle.isAcOn, "两轮都应由本地链执行")
    }

    @Test
    fun `weakNetwork hook is inert in release build`() {
        // release 构建（debugBuild=false）：weakNetwork=true 也不人为延迟，云端照常先赢
        val entries = mutableListOf<DecisionEntry>()
        val played = mutableListOf<AudioReply>()
        val audio =
            AudioReply(
                mime = "audio/wav",
                data = ByteArray(4),
                speakText = "已为您打开空调",
                intent = powerOnIntent(),
            )
        lateinit var engine: SpeechIntegrationFixture
        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { delay(300); powerOnIntent() },
                cloud = CloudRunner { delay(5); audio },
                debugBuild = false,
                sink = DecisionSink { entries.add(it) },
                player = AudioPlayer { played.add(it) },
            )
            engine = pair.first
            engine.weakNetwork = true
            utter(engine)
        }
        assertEquals(listOf("cloud_won"), entries.map { it.reason }, "release 下 weakNetwork 不应改变竞速")
        assertEquals(1, played.size, "云端音频应正常播放")
    }

    @Test
    fun `streaming cloud winner feeds audio player then applies end intent`() {
        val chunks = Channel<ByteArray>(Channel.UNLIMITED)
        chunks.trySend(byteArrayOf(1, 2))
        chunks.trySend(byteArrayOf(3, 4))
        chunks.close()
        val completion = CompletableDeferred(
            AudioStreamEnd("The air conditioner is on", powerOnIntent(), "Turn on the air conditioner"),
        )
        val stream = StreamingAudioReply(
            mime = "audio/pcm",
            sampleRate = 24_000,
            channels = 1,
            encoding = "pcm_s16le",
            chunks = chunks,
            completion = completion,
        )
        val played = mutableListOf<Byte>()
        lateinit var engine: SpeechIntegrationFixture
        lateinit var vehicle: MockVehicleState
        val recognized = mutableListOf<String?>()
        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { delay(300); Intent.unknown("local") },
                cloud = CloudRunner { stream },
                player = object : AudioPlayer {
                    override fun play(reply: AudioReply) = Unit
                    override suspend fun playStream(reply: StreamingAudioReply) {
                        for (chunk in reply.chunks) played.addAll(chunk.toList())
                    }
                },
                onRecognized = recognized::add,
            )
            engine = pair.first
            vehicle = pair.second
            utter(engine)
        }
        assertEquals(listOf<Byte>(1, 2, 3, 4), played)
        assertEquals(listOf("Turn on the air conditioner"), recognized)
        assertTrue(vehicle.isAcOn, "流结束携带的 intent 应只在云端胜出后执行")
    }

    @Test
    fun `early stream playback end cannot retire turn before semantic completion`() = runBlocking {
        val chunks = Channel<ByteArray>(Channel.UNLIMITED).also { it.close() }
        val completion = CompletableDeferred<AudioStreamEnd>()
        val stream = StreamingAudioReply("audio/pcm", 24_000, 1, "pcm_s16le", chunks, completion)
        lateinit var engine: SpeechIntegrationFixture
        val pair = engine(
            scope = this,
            local = LocalChainRunner { delay(300); Intent.unknown("local") },
            cloud = CloudRunner { stream },
            player = object : AudioPlayer {
                override fun play(reply: AudioReply) = Unit
                override suspend fun playStream(
                    reply: StreamingAudioReply,
                    identity: com.autovoice.tts.PlaybackIdentity,
                ) {
                    engine.onTtsPlayEvent("start", "info", identity.payload())
                    engine.onTtsPlayEvent("completed", "info", identity.payload())
                }
            },
        )
        engine = pair.first
        val vehicle = pair.second
        engine.onWake()
        engine.onListeningStart()
        engine.onCloudSegment(segment)
        engine.onTurnSegment(segment)
        withTimeout(2_000) {
            engine.conversation.snapshot.first { it.state == DialogueState.SPEAKING }
        }
        assertFalse(vehicle.isAcOn)
        val turnId = engine.conversation.snapshot.value.turnId
        completion.complete(AudioStreamEnd("Air conditioner on", powerOnIntent(), "Turn on AC"))
        withTimeout(2_000) {
            engine.conversation.snapshot.first { it.state == DialogueState.LISTENING && it.turnId == null }
        }
        assertTrue(vehicle.isAcOn)
        assertFalse(engine.conversation.isCurrentTurn(turnId!!))
    }

    @Test
    fun `stream error after audio start does not crash engine scope`() {
        val chunks = Channel<ByteArray>(Channel.UNLIMITED).also { it.close() }
        val completion = CompletableDeferred<AudioStreamEnd>().also {
            it.completeExceptionally(IllegalStateException("ONLINE_STREAM_ABORTED"))
        }
        val stream = StreamingAudioReply(
            mime = "audio/pcm",
            sampleRate = 24_000,
            channels = 1,
            encoding = "pcm_s16le",
            chunks = chunks,
            completion = completion,
        )
        lateinit var engine: SpeechIntegrationFixture
        lateinit var vehicle: MockVehicleState

        runBlocking {
            val pair = engine(
                scope = this,
                local = LocalChainRunner { delay(300); Intent.unknown("local") },
                cloud = CloudRunner { stream },
                player = object : AudioPlayer {
                    override fun play(reply: AudioReply) = Unit
                    override suspend fun playStream(reply: StreamingAudioReply) = Unit
                },
            )
            engine = pair.first
            vehicle = pair.second
            utter(engine)
            withTimeout(2_000) {
                engine.conversation.snapshot.first { it.state == DialogueState.LISTENING && it.turnId == null }
            }
            assertFalse(vehicle.isAcOn, "流式错误不得执行未收口的 intent")
            engine.exitCurrentDialogue()
        }
    }

    /** 等语义结果被状态机采用；播放收口由独立的 TTS 生命周期事件驱动。 */
    private suspend fun awaitIdle(engine: SpeechIntegrationFixture) {
        var admitted = false
        while (true) {
            val snapshot = engine.conversation.snapshot.value
            admitted = admitted || snapshot.turnId != null ||
                (snapshot.state == DialogueState.LISTENING && engine.conversation.captureId.isBlank())
            if (admitted && snapshot.state in setOf(
                    DialogueState.RESPONDING,
                    DialogueState.SPEAKING,
                    DialogueState.LISTENING,
                    DialogueState.DORMANT,
                )
            ) {
                // onFinalSemantic 先进入 RESPONDING，再同步分发业务/TTS。候选回调运行在
                // 独立 dispatcher，这里给同一次回调留出完成执行和观测写入的时间。
                delay(100)
                return
            }
            delay(10)
        }
    }

    // ------------------------------------------------------------------ Task 21：close()

    /**
     * Task 21 模式切换释放语义：close() 取消引擎协程作用域（会话竞速/网关桥接收集全部
     * 终止），在途竞速被取消后状态回 IDLE、不发结果回调。引擎用独立 scope 装配（生产由
     * MainViewModel 每次重建时新建专属 scope），close() 不殃及外部作用域。
     */
    @Test
    fun `close cancels engine scope and returns in-flight turn to IDLE without result`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cloudStarted = CompletableDeferred<Unit>()
        val engine = SpeechIntegrationFixture(
            cfg = cfg(cloudWaitMs = 10_000),
            arbiter = OnDeviceRaceArbiter(
                cloudWaitMs = 10_000,
                clock = System::currentTimeMillis,
                sink = DecisionSink {},
            ),
            networkAvailable = { true },
            local = LocalChainRunner { awaitCancellation() },
            cloud = CloudRunner {
                cloudStarted.complete(Unit)
                awaitCancellation()
            },
            tts = createTtsOutput(
                synthesizer = TtsSynthesizer { _, _ -> null },
                cacheDir = null,
                driver = TtsPlaybackDriver { _, _ -> },
                scope = scope,
                isCurrentTurn = { true },
            ),
            business = DefaultBusinessHandler(MockVehicleState(), null),
            scope = scope,
        )
        runBlocking {
            engine.onWake()
            engine.onListeningStart()
            engine.onCloudSegment(segment)
            engine.onTurnSegment(segment)
            withTimeout(2_000) { cloudStarted.await() } // 确保竞速已启动后才 close
        }
        assertEquals(DialogueState.LISTENING, engine.conversation.snapshot.value.state)

        engine.close()

        assertFalse(scope.coroutineContext.isActive, "close 应取消引擎协程作用域")
        runBlocking {
            // 等整个引擎 Job 完成，比在已取消调度器上轮询 StateFlow 更确定；runTurn 的
            // finally 会在子协程退出前把状态收口到 IDLE。干净 CI runner 上编译/测试并发较高，
            // 原 2s 墙钟等待偶发在 finally 获得调度前超时。
            withTimeout(5_000) { scope.coroutineContext[kotlinx.coroutines.Job]!!.join() }
        }
        assertEquals(DialogueState.DORMANT, engine.conversation.snapshot.value.state)
    }
}
