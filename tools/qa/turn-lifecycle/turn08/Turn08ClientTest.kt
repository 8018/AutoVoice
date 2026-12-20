package com.autovoice.voicebusiness

import com.autovoice.business.*
import com.autovoice.tts.*
import com.autovoice.voicecore.*
import com.autovoice.voiceengine.api.*
import com.autovoice.gatewayclient.GatewayPayloadParser
import com.google.gson.JsonParser
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.net.Socket
import java.io.PrintWriter

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class Turn08ClientTest {
    @Test fun receiver() = runTest {
        val port = java.io.File(System.getenv("P_PORT"))
        val deadline = System.nanoTime() + 90_000_000_000L
        while (port.length() == 0L && System.nanoTime() < deadline) Thread.sleep(50)
        Socket("127.0.0.1", port.readText().trim().toInt()).use { peer ->
            peer.soTimeout = 15000
            val input = peer.getInputStream().bufferedReader()
            val out = PrintWriter(peer.getOutputStream(), true, Charsets.UTF_8)
            for (point in listOf("CONTROL","BEFORE","QUEUED","WRITTEN","EXECUTED","LEGACY")) {
                assertEquals(point, input.readLine())
                val calls = mutableListOf<BusinessCommand>()
                val captions = mutableListOf<String>()
                val output = RecordingOutput()
                val engine = object : FakeEngine() {
                    override fun reserveText(requestId: String, text: String) = TextSubmission.ACCEPTED
                    override fun commitText(requestId: String): Boolean {
                        println("$point COMMIT $requestId")
                        out.println(requestId)
                        return true
                    }
                }
                val dm = VoiceBusinessService(output, BusinessHandler { command ->
                    calls += command
                    println("$point RECEIVER $command")
                    BusinessResult.applied(speakText = "已受理")
                }, backgroundScope, engine = engine, onReplyText = captions::add,
                    onGuardRejection = { println("$point REJECT $it") })
                fun submit(): String {
                    lateinit var id: String
                    assertEquals(TextSubmission.ACCEPTED, dm.submitText("退出对话") { id = it })
                    return id
                }
                fun deliver(id: String, raw: String) {
                    println("$point DELIVER $raw")
                    val frame = JsonParser.parseString(raw).asJsonObject
                    assertEquals("reply", frame["type"].asString)
                    val payload = frame.getAsJsonObject("payload")
                    assertEquals(id, payload["requestId"].asString)
                    assertEquals("text-$id", payload["segmentId"].asString)
                    val action = GatewayPayloadParser().reply(payload) as ActionReply
                    assertTrue(action.actionId.isNotBlank())
                    assertEquals("conversation", action.intent.domain)
                    assertEquals("exit_dialogue", action.intent.intent)
                    dm.onTurnResult(id, EngineResult.Cloud(action))
                    runCurrent()
                }
                val old = submit()
                val raw = input.readLine()
                val executed = point == "EXECUTED" || point == "CONTROL"
                if (executed) deliver(old, raw)
                if (point == "EXECUTED") {
                    // Counterexample to treating a written reply as necessarily unexecuted.
                    val failure = assertThrows(AssertionError::class.java) {
                        assertEquals(0, calls.count { it.recordId == old }, "WRITTEN oracle after early delivery")
                    }
                    println("NEGATIVE ${failure.message}")
                }
                val prior = calls.toList()
                val speech = output.spoken.toList()
                val text = captions.toList()
                assertEquals(if (executed) listOf(old) else emptyList(), prior.map { it.recordId })
                assertEquals(prior.map { it.recordId }, speech.map { it.first })
                assertEquals(prior.size, text.size)
                if (point == "CONTROL") {
                    out.println("APPLIED")
                } else {
                    val next = submit()
                    val active = input.readLine()
                    if (point in listOf("BEFORE","QUEUED")) assertEquals("HELD",raw)
                    else deliver(old,raw) // late delivery or a replay after execution
                    runCurrent()
                    assertEquals(prior, calls)
                    assertEquals(speech, output.spoken)
                    assertEquals(text, captions)
                    deliver(next,active)
                    deliver(next,active)
                    if (raw != "HELD") deliver(old,raw)
                    val expected = prior.map { it.recordId } + next
                    assertEquals(expected, calls.map { it.recordId })
                    assertEquals(expected, output.spoken.map { it.first })
                    assertEquals(text + "已受理", captions)
                    println("$point old=${calls.count { it.recordId == old }} active=${calls.count { it.recordId == next }} " +
                        "spoken=${output.spoken} captions=$captions")
                }
                dm.close()
            }
        }
    }

    private open class FakeEngine : EngineDialoguePort {
        override fun restartRecognitionForWake(doa: Int) = startRecognition(doa)
        override fun cancelText(requestId: String) = false
        override fun confirmTurn(recordId: String) = Unit
        override fun releaseReplyText(recordId: String) = Unit
        var startedZone: Int? = null
        var stoppedZone: Int? = null
        var lastRoute: MicrophoneRoute = MicrophoneRoute.Idle
        override fun startRecognition(doa: Int): EngineCommandResult {
            startedZone = doa
            return EngineCommandResult.Accepted
        }
        override fun stopRecognition(doa: Int): EngineCommandResult {
            stoppedZone = doa
            return EngineCommandResult.Accepted
        }
        override fun reserveText(requestId: String, text: String) = TextSubmission.NO_ROUTE
        override fun commitText(requestId: String) = false
        override fun setRoute(route: MicrophoneRoute) { lastRoute = route }
        override fun registerRecognitionListener(listener: RecognitionListener) = Registration {}
        override fun registerSemanticListener(listener: SemanticListener) = Registration {}
    }

    private class RecordingOutput : TtsOutput {
        override val speaking = kotlinx.coroutines.flow.MutableStateFlow(false)
        val spoken = mutableListOf<Pair<String, String>>()
        val stops = mutableListOf<PlaybackInterruptionReason>()

        override fun speak(turnId: String, text: String) { spoken += turnId to text }
        override fun play(turnId: String, reply: AudioReply) = Unit
        lateinit var completeStream: (AudioStreamEnd) -> Unit
        override fun playStream(turnId: String, reply: StreamingAudioReply, onComplete: (AudioStreamEnd) -> Unit) {
            completeStream = onComplete
        }
        override fun playRealtimeStream(
            token: RealtimePlaybackToken,
            reply: StreamingAudioReply,
            onComplete: (AudioStreamEnd) -> Unit,
        ) {
            completeRealtime = onComplete
        }
        lateinit var completeRealtime: (AudioStreamEnd) -> Unit
        override fun stop(reason: PlaybackInterruptionReason) { stops += reason }
    }
}
