package com.autovoice.dm.effect

import com.autovoice.business.api.DmEffect
import com.autovoice.business.api.BusinessHandler
import com.autovoice.business.api.BusinessResult
import com.autovoice.business.api.DmReceipt
import com.autovoice.business.api.ListeningPolicy
import com.autovoice.business.api.PlaybackStop
import com.autovoice.business.api.TaskEnd
import com.autovoice.business.api.TaskEndReason
import com.autovoice.business.api.TaskKey
import com.autovoice.tts.api.PlaybackInterruptionReason
import com.autovoice.tts.api.RealtimePlaybackToken
import com.autovoice.tts.api.TtsOutput
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.AudioStreamEnd
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voiceengine.api.EngineCommandResult
import com.autovoice.voiceengine.api.EngineDialoguePort
import com.autovoice.voiceengine.api.MicrophoneRoute
import com.autovoice.voiceengine.api.RecognitionListener
import com.autovoice.voiceengine.api.Registration
import com.autovoice.voiceengine.api.SemanticListener
import com.autovoice.voiceengine.api.TextSubmission
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EffectDispatcherTest {
    private val events = mutableListOf<String>()
    private val tts = RecordingTts(events)
    private val engine = RecordingEngine(events)
    private val dispatcher = EffectDispatcher(tts, engine)

    @Test
    fun `replacement before execution drops queued business and speech without undoing a committed call`() {
        var current = "a"
        val calls = mutableListOf<String>()
        val queue = EffectDispatcher(tts, engine, BusinessHandler {
            calls += it.recordId
            BusinessResult.rejected()
        })
        val intent = Intent("1.0", "seat", "heat_on", emptyMap(), 1.0, "test")
        fun enqueue(id: String) {
            queue.dispatchIf(DmEffect.ExecuteBusiness("s", id, intent), { current == id })
            queue.dispatchIf(DmEffect.Speak("s", id, text = id), { current == id })
        }
        tts.onSpeak = { _, text ->
            if (text == "a") {
                enqueue("a")
                current = "b"
                enqueue("b")
            }
        }
        enqueue("a")
        assertEquals(listOf("a", "b"), calls)
        assertEquals(listOf("speak:a:a", "speak:b:b"), events)
    }

    @Test
    fun `executes immutable effects in FIFO order outside the queue lock`() {
        tts.onSpeak = { _, text ->
            if (text == "first") dispatcher.dispatch(DmEffect.Speak("s", "r", text = "reentrant"))
        }
        dispatcher.dispatch(listOf(
            DmEffect.Speak("s", "r", text = "first"),
            DmEffect.SetListeningPolicy("s", "r", ListeningPolicy.TURN),
            DmEffect.StopPlayback("s", PlaybackStop.NEW_TURN),
        ))

        assertEquals(listOf(
            "speak:r:first",
            "route:Turn",
            "stop:NEW_TURN",
            "speak:r:reentrant",
        ), events)
        assertEquals(MicrophoneRoute.Turn, engine.lastRoute)
    }

    @Test
    fun `routes speak audio and follow up policy through adapters`() {
        dispatcher.dispatch(listOf(
            DmEffect.Speak("s", "r", audioReply = AudioReply("audio/wav", byteArrayOf(1))),
            DmEffect.SetListeningPolicy("s", "origin-r", ListeningPolicy.FOLLOW_UP),
            DmEffect.StopPlayback("s", PlaybackStop.INTERACTION_CLOSED),
        ))
        assertEquals(listOf(
            "play:r",
            "route:FollowUp(sessionId=s, originRecordId=origin-r)",
            "stop:INTERACTION_CLOSED",
        ), events)
    }

    @Test
    fun `unhandled runtime effects fail loudly instead of silently mutating state`() {
        assertThrows(UnsupportedOperationException::class.java) {
            dispatcher.dispatch(DmEffect.ExecuteBusiness(
                "s", "r", Intent("1.0", "seat", "heat_on", emptyMap(), 1.0, "test"),
            ))
        }
    }

    @Test
    fun `task presentation and end effects reach their registered consumers`() {
        val seen = mutableListOf<String>()
        dispatcher.observeTaskPresented { seen += "present:${it.key.ver}" }
        dispatcher.observeTaskEnded { seen += "end:${it.reason}" }
        val key = TaskKey("s", "r", 1)
        dispatcher.dispatch(DmEffect.PresentTask(key, "test-domain", "payload"))
        dispatcher.dispatch(DmEffect.EndTask(TaskEnd(key, TaskEndReason.COMPLETED)))
        assertEquals(listOf("present:1", "end:COMPLETED"), seen)
    }

    @Test
    fun `business executes through ExecuteBusiness and returns an identity-bound receipt`() {
        val commands = mutableListOf<String>()
        val withBusiness = EffectDispatcher(tts, engine, BusinessHandler { command ->
        commands += command.recordId
            BusinessResult.applied("已执行")
        })
        val intent = Intent("1.0", "seat", "heat_on", emptyMap(), 1.0, "test")
        var receipts: List<DmReceipt> = emptyList()
        var error: Throwable? = null
        withBusiness.dispatch(
            DmEffect.ExecuteBusiness("session", "record", intent, TaskKey("session", "record", 2)),
        ) { settled, failure ->
            receipts = settled
            error = failure
        }
        assertEquals(null, error)
        assertEquals(listOf("record"), commands)
        val completed = receipts.single() as DmReceipt.BusinessCompleted
        assertEquals("session", completed.sessionId)
        assertEquals("record", completed.recordId)
        assertEquals(2, completed.ver)
        assertEquals(BusinessResult.Status.APPLIED, completed.result.status)
        assertEquals("已执行", completed.result.speakText)
    }

    @Test
    fun `context publish and close are delivered in the same FIFO effect stream`() {
        val seen = mutableListOf<String>()
        dispatcher.observeContext { seen += it::class.simpleName ?: "effect" }
        val key = TaskKey("s", "r", 1)
        dispatcher.dispatch(listOf(
            DmEffect.PublishContext(key, mapOf("status" to "EXECUTING")),
            DmEffect.CloseContext(key),
        ))
        assertEquals(listOf("PublishContext", "CloseContext"), seen)
    }

    @Test
    fun `dispatch callback fires on another drain thread and receives its receipt`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        tts.onSpeak = { _, text ->
            if (text == "hold") {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }
        }
        val d = EffectDispatcher(tts, engine, BusinessHandler { BusinessResult.applied("done") })
        val owner = Executors.newFixedThreadPool(2)
        try {
            val held = owner.submit { d.dispatch(DmEffect.Speak("s", "hold", text = "hold")) }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val settled = CountDownLatch(1)
            val receipts = java.util.concurrent.atomic.AtomicReference<List<DmReceipt>>(emptyList())
            val waiting = owner.submit<Unit> {
                d.dispatch(
                    DmEffect.ExecuteBusiness(
                        "s", "r", Intent("1.0", "seat", "heat_on", emptyMap(), 1.0, "test"),
                    ),
                ) { result, _ ->
                    receipts.set(result)
                    settled.countDown()
                }
            }
            Thread.sleep(50)
            release.countDown()
            held.get(3, TimeUnit.SECONDS)
            waiting.get(3, TimeUnit.SECONDS)
            assertTrue(settled.await(3, TimeUnit.SECONDS))
            val receipt = receipts.get().single() as DmReceipt.BusinessCompleted
            assertEquals("r", receipt.recordId)
            assertEquals("done", receipt.result.speakText)
        } finally {
            release.countDown()
            owner.shutdownNow()
        }
    }

    @Test
    fun `stream audio effect reaches TTS and emits its completion to observers`() {
        val stream = StreamingAudioReply(
            "audio/pcm", 16_000, 1, "pcm16",
            kotlinx.coroutines.channels.Channel(),
            kotlinx.coroutines.CompletableDeferred(),
        )
        val endings = mutableListOf<String>()
        dispatcher.observeStreamCompleted { effect, end -> endings += "${effect.recordId}:${end.speakText}" }
        tts.completion = AudioStreamEnd("finished")

        dispatcher.dispatch(DmEffect.StreamAudio("session", "record", stream))

        assertEquals(listOf("stream:record"), events)
        assertEquals(listOf("record:finished"), endings)
    }

    @Test
    fun `realtime stream effect reaches TTS and emits its completion`() {
        val stream = StreamingAudioReply(
            "audio/pcm", 16_000, 1, "pcm16",
            kotlinx.coroutines.channels.Channel(),
            kotlinx.coroutines.CompletableDeferred(),
        )
        val endings = mutableListOf<String>()
        dispatcher.observeRealtimeCompleted { effect, end -> endings += "${effect.responseId}:${end.speakText}" }
        tts.realtimeCompletion = AudioStreamEnd("finished")

        dispatcher.dispatch(DmEffect.StreamRealtimeAudio("realtime:9", "response-1", 9, stream))

        assertEquals(listOf("realtime:9:response-1"), events)
        assertEquals(listOf("response-1:finished"), endings)
    }

    @Test
    fun `business exception settles as a failed receipt without blocking the queue`() {
        val d = EffectDispatcher(tts, engine, BusinessHandler { throw IllegalStateException("boom") })
        var receipts: List<DmReceipt> = emptyList()
        var error: Throwable? = null
        d.dispatch(
            DmEffect.ExecuteBusiness("s", "r", Intent("1.0", "seat", "heat_on", emptyMap(), 1.0, "test")),
        ) { settled, failure ->
            receipts = settled
            error = failure
        }
        assertEquals(null, error)
        assertTrue(receipts.single() is DmReceipt.BusinessFailed)
    }

    @Test
    fun `throwing settlement callback is invoked only once`() {
        var calls = 0
        assertThrows(IllegalStateException::class.java) {
            dispatcher.dispatch(DmEffect.Speak("s", "r", text = "hello")) { _, _ ->
                calls++
                throw IllegalStateException("observer failed")
            }
        }
        assertEquals(1, calls)
    }

    private class RecordingTts(private val events: MutableList<String>) : TtsOutput {
        override val speaking = MutableStateFlow(false)
        var onSpeak: (String, String) -> Unit = { _, _ -> }
        var completion: AudioStreamEnd? = null
        var realtimeCompletion: AudioStreamEnd? = null
        override fun speak(turnId: String, text: String) {
            events += "speak:$turnId:$text"
            onSpeak(turnId, text)
        }
        override fun play(turnId: String, reply: AudioReply) { events += "play:$turnId" }
        override fun playStream(turnId: String, reply: StreamingAudioReply, onComplete: (AudioStreamEnd) -> Unit) {
            events += "stream:$turnId"
            completion?.let(onComplete)
        }
        override fun playRealtimeStream(token: RealtimePlaybackToken, reply: StreamingAudioReply, onComplete: (AudioStreamEnd) -> Unit) {
            events += "realtime:${token.generation}:${token.responseId}"
            realtimeCompletion?.let(onComplete)
        }
        override fun stop(reason: PlaybackInterruptionReason) { events += "stop:${reason.name}" }
    }

    private class RecordingEngine(private val events: MutableList<String>) : EngineDialoguePort {
        var lastRoute: MicrophoneRoute = MicrophoneRoute.Idle
        override fun setRoute(route: MicrophoneRoute) { this.lastRoute = route; events += "route:$route" }
        override fun restartRecognitionForWake(doa: Int) = startRecognition(doa)
        override fun confirmTurn(recordId: String) = Unit
        override fun releaseReplyText(recordId: String) = Unit
        override fun reserveText(requestId: String, text: String) = TextSubmission.NO_ROUTE
        override fun commitText(requestId: String) = false
        override fun cancelText(requestId: String) = false
        override fun startRecognition(doa: Int): EngineCommandResult = EngineCommandResult.Accepted
        override fun stopRecognition(doa: Int): EngineCommandResult = EngineCommandResult.Accepted
        override fun registerRecognitionListener(listener: RecognitionListener): Registration = Registration {}
        override fun registerSemanticListener(listener: SemanticListener): Registration = Registration {}
    }
}
