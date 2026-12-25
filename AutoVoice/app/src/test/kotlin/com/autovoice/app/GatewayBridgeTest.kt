package com.autovoice.app

import com.autovoice.common.GatewayBridge
import com.autovoice.common.GatewayRemoteException
import com.autovoice.common.GatewaySpeechCommunication
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.gatewayclient.GatewayException
import com.autovoice.voicecore.AsrResult
import com.autovoice.voicecore.AsrSink
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voicecore.TextReply
import com.autovoice.voiceengine.api.arbiter.DecisionSink
import com.autovoice.voiceengine.cloud.CloudAsrEngine
import com.autovoice.voiceengine.cloud.CloudNluEngine
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString.Companion.toByteString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test

/**
 * 网关事件桥对账测试（fix round 1）：真实 GatewayClient + 真实 GatewayBridge，
 * MockWebServer 假扮网关。验证 reply / error 按 payload 的 segmentId 与当前话语的等待槽
 * 关联（protocol.md §3.2）：
 *  - 匹配的 reply 完成当前槽；
 *  - 上一轮迟到的 reply（旧 segmentId）不得完成当前槽；
 *  - 他轮的 error 不得让当前槽异常失败（槽不被污染，随后匹配 reply 仍正常完成）；
 *  - 匹配的 error 让当前槽立即失败；
 *  - 未携带 segmentId 的 error（客户端合成的传输错误）仍按当前话语快速失败。
 */
class GatewayBridgeTest {

    private val gson = Gson()

    /** 假扮网关的 MockWebServer：接 hello 回 ready；测试可经 [sendText] 主动推送下行帧。 */
    private class FakeGatewayServer {
        val server = MockWebServer()
        val closed = CountDownLatch(1)
        val serverLog = java.util.concurrent.ConcurrentLinkedQueue<String>()

        @Volatile
        var ws: WebSocket? = null

        fun upgrade(): MockResponse =
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    ws = webSocket
                    serverLog.add("onOpen")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    serverLog.add("onMessage: $text")
                    val root = Gson().fromJson(text, JsonObject::class.java)
                    if (root.get("type")?.asString == "hello") {
                        webSocket.send(
                            """{"type":"ready","payload":{"sessionId":"srv-sess-1","language":"zh-CN","protocolVersion":"1.0"}}""",
                        )
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    serverLog.add("onFailure: ${t.message}")
                }

                // MockWebServer 服务端不会自动回 close 帧：onClosing 回一帧，close 握手才能完成
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    serverLog.add("onClosing: $code $reason")
                    webSocket.close(1000, "close reply")
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    serverLog.add("onClosed: $code $reason")
                    closed.countDown()
                }
            })

        /** 启动并预置一次 WS upgrade 响应（与 GatewayClientTest.FakeGateway 一致，勿漏 enqueue）。 */
        fun start() {
            server.enqueue(upgrade())
            server.start()
        }

        fun sendText(text: String) {
            assertTrue(ws?.send(text) == true, "下行帧应发送成功")
        }

        fun sendBinary(bytes: ByteArray) {
            assertTrue(ws?.send(bytes.toByteString()) == true, "下行二进制帧应发送成功")
        }

        fun closeAll(client: GatewayClient, okHttp: OkHttpClient) {
            client.disconnect()
            assertTrue(
                closed.await(3, TimeUnit.SECONDS),
                "等待服务端收到 close 握手超时；serverLog=${serverLog.toList()}",
            )
            server.shutdown()
            okHttp.dispatcher.executorService.shutdown()
        }
    }

    private fun replyFrame(segmentId: String, text: String): String =
        """{"type":"reply","payload":{"kind":"text","text":"$text","speakText":"$text","segmentId":"$segmentId"}}"""

    private fun errorFrame(code: String, message: String, segmentId: String? = null): String {
        val seg = if (segmentId != null) ""","segmentId":"$segmentId"""" else ""
        return """{"type":"error","payload":{"code":"$code","message":"$message"$seg}}"""
    }

    /** B5：pending 占位帧（协议 §4.8，LLM 处理中——独立消息，不是 reply）。 */
    private fun pendingFrame(segmentId: String): String =
        """{"type":"pending","payload":{"segmentId":"$segmentId","text":"正在处理，请稍候"}}"""

    private fun partialFrame(type: String, segmentId: String, text: String, isFinal: Boolean): String =
        """{"type":"$type","payload":{"segmentId":"$segmentId","text":"$text","isFinal":$isFinal}}"""

    // ------------------------------------------------------------------ 用例

    @Test
    fun `realtime chat accepts unsolicited audio and speech start interrupts it`() = runBlocking {
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val replyRef = AtomicReference<StreamingAudioReply?>()
        val speechStarted = CountDownLatch(1)
        val bridge = speechBridgeFixture(
            client = client,
            sink = DecisionSink {},
            scope = bridgeScope,
            onChatReply = { replyRef.set(it) },
            onChatSpeechStarted = { speechStarted.countDown() },
        )
        try {
            client.connect()
            bridge.beginChat("chat-test")
            gateway.sendText("""{"type":"chat_ready","payload":{"sessionId":"srv-sess-1"}}""")
            bridge.awaitChatReady("chat-test")
            gateway.sendText(
                """{"type":"audio_reply_start","payload":{"segmentId":"chat-1","mime":"audio/pcm","sampleRate":24000,"channels":1,"encoding":"pcm_s16le","chat":true}}""",
            )
            repeat(20) {
                if (replyRef.get() != null) return@repeat
                delay(10)
            }
            val reply = replyRef.get() ?: fail("chat stream should not need a normal reply slot")
            gateway.sendBinary(byteArrayOf(1, 2, 3))
            assertTrue(reply.chunks.receive().contentEquals(byteArrayOf(1, 2, 3)))
            gateway.sendText("""{"type":"chat_speech_started","payload":{"sessionId":"srv-sess-1"}}""")
            assertTrue(speechStarted.await(2, TimeUnit.SECONDS))
            assertTrue(reply.completion.isCancelled || reply.completion.isCompleted)
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    @Test
    fun `realtime chat ignores tagged frames from a previous generation`() = runBlocking {
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val replies = Channel<StreamingAudioReply>(Channel.BUFFERED)
        val recognized = Channel<String>(Channel.BUFFERED)
        val speechStarted = CountDownLatch(1)
        val bridge = speechBridgeFixture(
            client = client,
            sink = DecisionSink {},
            scope = bridgeScope,
            onChatReply = { replies.trySend(it) },
            onAsrResult = { text, _, _ -> recognized.trySend(text) },
            onChatSpeechStarted = { speechStarted.countDown() },
        )
        try {
            client.connect()
            bridge.beginChat("chat-new")
            gateway.sendText("""{"type":"chat_ready","payload":{"sessionId":"srv-sess-1","chatId":"chat-old"}}""")
            gateway.sendText("""{"type":"chat_ready","payload":{"sessionId":"srv-sess-1","chatId":"chat-new"}}""")
            bridge.awaitChatReady("chat-new")

            gateway.sendText("""{"type":"asr_partial","payload":{"chat":true,"chatId":"chat-old","text":"旧识别","isFinal":true}}""")
            gateway.sendText("""{"type":"chat_speech_started","payload":{"sessionId":"srv-sess-1","chatId":"chat-old"}}""")
            gateway.sendText("""{"type":"error","payload":{"code":"CHAT_STREAM_CLOSED","message":"old stream closed","chatId":"chat-old"}}""")
            gateway.sendText("""{"type":"audio_reply_start","payload":{"segmentId":"old-segment","mime":"audio/pcm","sampleRate":24000,"channels":1,"encoding":"pcm_s16le","chat":true,"chatId":"chat-old"}}""")
            gateway.sendText("""{"type":"audio_reply_start","payload":{"segmentId":"new-segment","mime":"audio/pcm","sampleRate":24000,"channels":1,"encoding":"pcm_s16le","chat":true,"chatId":"chat-new"}}""")
            val reply = kotlinx.coroutines.withTimeout(2_000) { replies.receive() }
            assertEquals(24_000, reply.sampleRate)
            assertTrue(replies.tryReceive().isFailure)
            assertTrue(recognized.tryReceive().isFailure)
            assertEquals(1L, speechStarted.count)
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    @Test
    fun `realtime chat connection failure unblocks the matching ready wait`() = runBlocking {
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = speechBridgeFixture(client, DecisionSink {}, bridgeScope)
        try {
            client.connect()
            bridge.beginChat("chat-new")
            gateway.sendText("""{"type":"error","payload":{"code":"CHAT_CONNECT_FAILED","message":"provider failed","chatId":"chat-old"}}""")
            gateway.sendText("""{"type":"error","payload":{"code":"CHAT_CONNECT_FAILED","message":"provider failed","chatId":"chat-new"}}""")
            val thrown = try {
                kotlinx.coroutines.withTimeout(2_000) { bridge.awaitChatReady("chat-new") }
                fail("matching chat failure should unblock the ready wait")
            } catch (error: GatewayRemoteException) {
                error
            }
            assertEquals("CHAT_CONNECT_FAILED", thrown.code)
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    @Test
    fun `realtime chat stream closing before ready fails immediately`() = runBlocking {
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val failed = CountDownLatch(1)
        val bridge = speechBridgeFixture(
            client = client,
            sink = DecisionSink {},
            scope = bridgeScope,
            onChatFailure = { failed.countDown() },
        )
        try {
            client.connect()
            bridge.beginChat("chat-opening")
            gateway.sendText("""{"type":"error","payload":{"code":"CHAT_STREAM_FAILED","message":"upstream closed","chatId":"chat-opening"}}""")
            val thrown = try {
                kotlinx.coroutines.withTimeout(2_000) { bridge.awaitChatReady("chat-opening") }
                fail("closed opening stream should fail before the ready timeout")
            } catch (error: GatewayRemoteException) {
                error
            }
            assertEquals("CHAT_STREAM_FAILED", thrown.code)
            assertTrue(failed.await(2, TimeUnit.SECONDS))
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    @Test
    fun `matching reply completes the slot`() = runBlocking {
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        // 桥收集器是无限循环协程：挂在独立 scope 上，finally 里 cancel，避免 runBlocking 等子协程永不返回
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = speechBridgeFixture(client, DecisionSink {}, bridgeScope)
        try {
            client.connect()
            val slot = bridge.newReplySlot("seg-1")
            gateway.sendText(replyFrame("seg-1", "匹配回复"))
            val reply = slot.await()
            assertTrue(reply is TextReply, "匹配的 reply 应完成当前槽")
            assertEquals("匹配回复", (reply as TextReply).text)
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    @Test
    fun `overlapping old and new turns keep independent reply slots`() = runBlocking {
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = speechBridgeFixture(client, DecisionSink {}, bridgeScope)
        try {
            client.connect()
            val old = bridge.newReplySlot("seg-old", "utt-old")
            val newest = bridge.newReplySlot("seg-new", "utt-new")
            gateway.sendText(replyFrame("seg-old", "旧轮自然完成"))
            gateway.sendText(replyFrame("seg-new", "新轮回复"))

            assertEquals("旧轮自然完成", (old.await() as TextReply).text)
            assertEquals("新轮回复", (newest.await() as TextReply).text)
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    @Test
    fun `stale reply from previous utterance does not complete current slot`() = runBlocking {
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        // 桥收集器是无限循环协程：挂在独立 scope 上，finally 里 cancel，避免 runBlocking 等子协程永不返回
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = speechBridgeFixture(client, DecisionSink {}, bridgeScope)
        try {
            client.connect()
            val slot = bridge.newReplySlot("seg-new")
            // 上一轮话语迟到的 reply（旧 segmentId）先到达
            gateway.sendText(replyFrame("seg-old", "旧回复"))
            delay(150)
            assertFalse(slot.isCompleted, "上一轮迟到的 reply 不得完成当前槽")
            // 本轮的 reply 到达 → 正常完成
            gateway.sendText(replyFrame("seg-new", "本轮回复"))
            val reply = slot.await()
            assertTrue(reply is TextReply)
            assertEquals("本轮回复", (reply as TextReply).text)
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    @Test
    fun `mismatched error does not exceptionally complete current slot`() = runBlocking {
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        // 桥收集器是无限循环协程：挂在独立 scope 上，finally 里 cancel，避免 runBlocking 等子协程永不返回
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = speechBridgeFixture(client, DecisionSink {}, bridgeScope)
        try {
            client.connect()
            val slot = bridge.newReplySlot("seg-new")
            // 上一轮话语的 error（旧 segmentId）先到达
            gateway.sendText(errorFrame("ASR_FAILED", "上轮失败", "seg-old"))
            delay(150)
            assertFalse(slot.isCompleted, "他轮的 error 不得让当前槽异常失败")
            // 槽未被污染：匹配的 reply 随后仍能正常完成
            gateway.sendText(replyFrame("seg-new", "本轮回复"))
            val reply = slot.await()
            assertTrue(reply is TextReply)
            assertEquals("本轮回复", (reply as TextReply).text)
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    @Test
    fun `matching error fails the slot exceptionally`() = runBlocking {
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        // 桥收集器是无限循环协程：挂在独立 scope 上，finally 里 cancel，避免 runBlocking 等子协程永不返回
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = speechBridgeFixture(client, DecisionSink {}, bridgeScope)
        try {
            client.connect()
            val slot = bridge.newReplySlot("seg-new")
            gateway.sendText(errorFrame("ASR_FAILED", "本轮失败", "seg-new"))
            val thrown = try {
                slot.await()
                fail("匹配的 error 应让当前槽异常失败")
            } catch (e: GatewayException) {
                e
            }
            assertTrue(thrown.message!!.contains("ASR_FAILED"), thrown.message)
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    @Test
    fun `error without segmentId still fails the slot fast`() = runBlocking {
        // 客户端合成的传输错误（CONNECTION_FAILED 等）不携带 segmentId：无从对账，按当前话语快速失败
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        // 桥收集器是无限循环协程：挂在独立 scope 上，finally 里 cancel，避免 runBlocking 等子协程永不返回
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = speechBridgeFixture(client, DecisionSink {}, bridgeScope)
        try {
            client.connect()
            val slot = bridge.newReplySlot("seg-new")
            gateway.sendText(errorFrame("CONNECTION_FAILED", "websocket failure"))
            val thrown = try {
                slot.await()
                fail("传输错误应让当前槽快速失败")
            } catch (e: GatewayException) {
                e
            }
            assertTrue(thrown.message!!.contains("CONNECTION_FAILED"), thrown.message)
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    @Test
    fun `matching ASR partial updates recognition before final reply`() = runBlocking {
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val recognized = Channel<Triple<String, Boolean, String>>(Channel.BUFFERED)
        val bridge = speechBridgeFixture(
            client = client,
            sink = DecisionSink {},
            scope = bridgeScope,
            onAsrResult = { text, isFinal, turnId ->
                recognized.trySend(Triple(text, isFinal, turnId))
            },
        )
        try {
            client.connect()
            val slot = bridge.newReplySlot("seg-1", "turn-1")
            gateway.sendText(partialFrame("asr_partial", "seg-1", "打开车", false))
            assertEquals(Triple("打开车", false, "turn-1"), recognized.receive())
            assertFalse(slot.isCompleted, "ASR partial 只更新识别框，不应等待或完成语义回复")
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    @Test
    fun `ASR text and turn establishment are independent events`() = runBlocking {
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val recognized = Channel<String>(Channel.BUFFERED)
        val established = Channel<String>(Channel.BUFFERED)
        val bridge = speechBridgeFixture(
            client = client,
            sink = DecisionSink {},
            scope = bridgeScope,
            onAsrResult = { text, _, _ -> recognized.trySend(text) },
            onAsrTurnEstablished = { established.trySend(it) },
        )
        try {
            client.connect()
            bridge.newReplySlot("seg-1", "turn-1")

            gateway.sendText(partialFrame("asr_partial", "seg-1", "打开车", false))
            assertEquals("打开车", recognized.receive())
            assertTrue(established.tryReceive().isFailure, "识别文本不得隐式建立新轮")

            gateway.sendText(
                """{"type":"asr_turn_started","payload":{"segmentId":"seg-1"}}""",
            )
            assertEquals("turn-1", established.receive())
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    @Test
    fun `voice owned cloud engines share one request while ASR publishes before NLU`() = runBlocking {
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = GatewayBridge(client, bridgeScope)
        val recognized = Channel<AsrResult>(Channel.BUFFERED)
        var requests = 0
        val communication = GatewaySpeechCommunication(bridge, { _, _ -> error("No text request in bridge fixture") }) { _, _ ->
            requests++
            bridge.newReplySlot("seg-1", "turn-1").await()
        }
        val asr = CloudAsrEngine(communication, { _, _, _ -> }, {}).also { it.register() }
        val nlu = CloudNluEngine(
            communication, DecisionSink {}, Channel(Channel.BUFFERED), {}, { _, _, _ -> },
        ).also { it.register() }
        try {
            client.connect()
            asr.recognize("turn-1", byteArrayOf(1, 2), object : AsrSink {
                override fun onTranscript(result: AsrResult) { recognized.trySend(result) }
                override fun onTurnEstablished() = Unit
            })
            val semantic = async { nlu.understand("turn-1", byteArrayOf(1, 2), null) }
            repeat(50) {
                if (requests == 1) return@repeat
                delay(10)
            }
            assertEquals(1, requests)
            gateway.sendText(partialFrame("asr_partial", "seg-1", "导航到机场", false))
            assertEquals(AsrResult("导航到机场", false), recognized.receive())
            assertFalse(semantic.isCompleted, "ASR partial must not complete the NLU candidate")
            gateway.sendText(replyFrame("seg-1", "好的"))
            assertEquals("好的", (semantic.await() as TextReply).text)
            assertEquals(1, requests, "ASR and NLU must not each start a cloud request")
        } finally {
            asr.release("turn-1")
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    @Test
    fun `realtime chat ASR updates recognition without a normal reply slot`() = runBlocking {
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val recognized = Channel<Triple<String, Boolean, String>>(Channel.BUFFERED)
        val bridge = speechBridgeFixture(
            client = client,
            sink = DecisionSink {},
            scope = bridgeScope,
            onAsrResult = { text, isFinal, turnId ->
                recognized.trySend(Triple(text, isFinal, turnId))
            },
        )
        try {
            client.connect()
            bridge.beginChat("chat-test")
            gateway.sendText(
                """{"type":"asr_partial","payload":{"text":"今天天气","isFinal":true,"chat":true}}""",
            )
            assertEquals(Triple("今天天气", true, ""), recognized.receive())
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    @Test
    fun `matching reply partial updates reply text before audio or final reply`() = runBlocking {
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val replies = Channel<Pair<String, Boolean>>(Channel.BUFFERED)
        val bridge = speechBridgeFixture(
            client = client,
            sink = DecisionSink {},
            scope = bridgeScope,
            onReplyText = { text, isFinal, _ -> replies.trySend(text to isFinal) },
        )
        try {
            client.connect()
            val slot = bridge.newReplySlot("seg-1")
            gateway.sendText(partialFrame("reply_partial", "seg-1", "好的，正在", false))
            assertEquals("好的，正在" to false, replies.receive())
            assertFalse(slot.isCompleted, "回复文本 partial 应在音频流/最终回复完成前上屏")
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    // ------------------------------------------------ B5：pending 占位帧（LLM 处理中）

    @Test
    fun `matching pending signals the arbiter channel and UI callback`() = runBlocking {
        // pending 帧对账通过 → 仲裁器扩展窗口信号 + UI"处理中…"回调（不碰 reply 槽）
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val signals = Channel<Unit>(Channel.BUFFERED)
        var uiCallback = 0
        val bridge = speechBridgeFixture(
            client = client,
            sink = DecisionSink {},
            scope = bridgeScope,
            pendingSignals = signals,
            onPendingReceived = { _ -> uiCallback++ },
        )
        try {
            client.connect()
            val slot = bridge.newReplySlot("seg-1")
            gateway.sendText(pendingFrame("seg-1"))
            delay(150)
            assertTrue(signals.tryReceive().getOrNull() != null, "匹配的 pending 应发出仲裁器信号")
            assertEquals(1, uiCallback, "匹配的 pending 应触发 UI 回调")
            assertFalse(slot.isCompleted, "pending 是占位消息，不得 complete reply 槽（final 还要来）")
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    @Test
    fun `stale pending from previous utterance is dropped`() = runBlocking {
        // 上一轮迟到的 pending（旧 segmentId）→ 丢弃：不发信号、不触发 UI 回调、槽不受影响
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val signals = Channel<Unit>(Channel.BUFFERED)
        var uiCallback = 0
        val bridge = speechBridgeFixture(
            client = client,
            sink = DecisionSink {},
            scope = bridgeScope,
            pendingSignals = signals,
            onPendingReceived = { _ -> uiCallback++ },
        )
        try {
            client.connect()
            val slot = bridge.newReplySlot("seg-new")
            gateway.sendText(pendingFrame("seg-old"))
            delay(150)
            assertTrue(signals.tryReceive().getOrNull() == null, "旧轮的 pending 不得发信号")
            assertEquals(0, uiCallback, "旧轮的 pending 不得触发 UI 回调")
            // 槽未被污染：本轮的 reply 随后仍正常完成
            gateway.sendText(replyFrame("seg-new", "本轮回复"))
            val reply = slot.await()
            assertTrue(reply is TextReply)
            assertEquals("本轮回复", (reply as TextReply).text)
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }

    @Test
    fun `pending without reply slot is dropped`() = runBlocking {
        // 无话语在途（无槽）→ pending 丢弃：不发信号、不触发 UI 回调
        val gateway = FakeGatewayServer()
        gateway.start()
        val okHttp = OkHttpClient()
        val client = GatewayClient("ws://localhost:${gateway.server.port}/", okHttp, gson)
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val signals = Channel<Unit>(Channel.BUFFERED)
        var uiCallback = 0
        val bridge = speechBridgeFixture(
            client = client,
            sink = DecisionSink {},
            scope = bridgeScope,
            pendingSignals = signals,
            onPendingReceived = { _ -> uiCallback++ },
        )
        try {
            client.connect()
            gateway.sendText(pendingFrame("seg-orphan"))
            delay(150)
            assertTrue(signals.tryReceive().getOrNull() == null, "无槽时 pending 不得发信号")
            assertEquals(0, uiCallback, "无槽时 pending 不得触发 UI 回调")
        } finally {
            bridgeScope.cancel()
            gateway.closeAll(client, okHttp)
        }
    }
}
