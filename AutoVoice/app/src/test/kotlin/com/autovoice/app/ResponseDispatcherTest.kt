package com.autovoice.app

import com.autovoice.business.api.BusinessHandler
import com.autovoice.business.vehicle.MockVehicleState
import com.autovoice.dm.ResponseDispatcher
import com.autovoice.business.DefaultBusinessHandler
import com.autovoice.tts.TtsPlaybackDriver
import com.autovoice.tts.TtsSynthesizer
import com.autovoice.tts.createTtsOutput
import com.autovoice.voicecore.ActionReply
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.TextReply
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** 回复文本必须由分发器上报到回复窗口(不再依赖播放器适配器的副作用)。 */
class ResponseDispatcherTest {

    @Test
    fun adoptedReplyReplacesCloudGuess() {
        val texts = mutableListOf<String>()
        dispatcher(adopted = object : com.autovoice.business.api.AdoptedInputHandler {
            override fun capture(turnId: String, text: String?) = Unit
            override fun transcript(turnId: String, text: String) = Unit
            override fun adopt(turn: com.autovoice.business.api.AdoptedTurn) = if (turn.turnId == "t2") "终点是机场，请确认行程" else null
        }) { texts += it }
            .dispatchCloud("t2", TextReply("没有找到地点", asrText = "第二个"))
        assertEquals(listOf("终点是机场，请确认行程"), texts)
    }

    private fun dispatcher(adopted: com.autovoice.business.api.AdoptedInputHandler? = null, onReplyText: (String) -> Unit): ResponseDispatcher {
        val output = createTtsOutput(
            synthesizer = TtsSynthesizer { _, _ -> null },
            cacheDir = null,
            driver = TtsPlaybackDriver { _, _ -> },
            scope = CoroutineScope(Dispatchers.Default),
            isCurrentTurn = { true },
            onEmptyOutput = {},
        )
        return ResponseDispatcher(
            output = output,
            business = DefaultBusinessHandler(MockVehicleState()),
            isCurrentRecord = { true },
            onRecognized = {},
            onReplyText = onReplyText,
            adoptedInput = adopted,
        )
    }

    @Test
    fun `cloud audio reply text is shown in reply window`() {
        val texts = mutableListOf<String>()
        dispatcher { texts += it }
            .dispatchCloud("t1", AudioReply("audio/wav", byteArrayOf(1), speakText = "好的，已为您打开空调"))
        assertEquals(listOf("好的，已为您打开空调"), texts)
    }

    @Test
    fun `cloud text reply text is shown in reply window`() {
        val texts = mutableListOf<String>()
        dispatcher { texts += it }
            .dispatchCloud("t1", TextReply("已为您打开空调"))
        assertEquals(listOf("已为您打开空调"), texts)
    }

    @Test
    fun `successful cloud action reply speakText is shown in reply window`() {
        val texts = mutableListOf<String>()
        dispatcher { texts += it }
            .dispatchCloud(
                "t1",
                ActionReply(
                    intent = Intent("1.0", "climate", "power_on", emptyMap(), 0.9, "protocol"),
                    speakText = "已为您打开空调",
                ),
            )
        assertEquals(listOf("已为您打开空调"), texts)
    }

    @Test
    fun `failed action reports failure instead of success text`() {
        val texts = mutableListOf<String>()
        dispatcher { texts += it }.dispatchCloud(
            "t1",
            ActionReply(
                intent = Intent("1.0", "climate", "set_temperature", emptyMap(), 0.9, "protocol"),
                speakText = "已设置温度",
            ),
        )
        assertEquals(listOf("这个操作没有执行，请再说一次"), texts)
    }

    @Test
    fun `duplicate callback is ignored without false failure speech`() {
        val texts = mutableListOf<String>()
        val dispatcher = dispatcher { texts += it }
        val reply = ActionReply(
            intent = Intent("1.0", "climate", "power_on", emptyMap(), 0.9, "protocol"),
            speakText = "已为您打开空调",
        )
        dispatcher.dispatchCloud("t1", reply)
        dispatcher.dispatchCloud("t1", reply)
        assertEquals(listOf("已为您打开空调"), texts)
    }

    @Test
    fun `blank reply text is not reported to reply window`() {
        val texts = mutableListOf<String>()
        dispatcher { texts += it }
            .dispatchCloud("t1", AudioReply("audio/wav", byteArrayOf(1), speakText = "  "))
        assertEquals(emptyList<String>(), texts)
    }

    @Test
    fun `silent local business result is reported as no output`() {
        val dispatcher = dispatcher {}
        val result = dispatcher.dispatchLocal(
            "t1",
            com.autovoice.voicecore.NluResult(
                Intent("1.0", "navigation", "navigate", emptyMap(), 0.9, "protocol"),
                "导航去机场",
            ),
        )
        assertEquals(ResponseDispatcher.Outcome.NO_OUTPUT, result)
    }

    @Test
    fun `unknown local intent replies and speaks fallback phrase`() {
        val texts = mutableListOf<String>()
        val spoken = mutableListOf<String>()
        val output = createTtsOutput(
            synthesizer = TtsSynthesizer { text, _ -> spoken += text; null },
            cacheDir = null,
            driver = TtsPlaybackDriver { _, _ -> },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            isCurrentTurn = { true },
        )
        val dispatcher = ResponseDispatcher(
            output = output,
            business = BusinessHandler { error("unknown intent must not invoke business execution") },
            isCurrentRecord = { true },
            onRecognized = {},
            onReplyText = { texts += it },
        )
        val result = dispatcher.dispatchLocal(
            "t1",
            com.autovoice.voicecore.NluResult(Intent.unknown("rule.nlu"), "今天天气怎么样"),
        )
        assertEquals(ResponseDispatcher.Outcome.OUTPUT_REQUESTED, result)
        assertEquals(listOf(ResponseDispatcher.LOCAL_UNKNOWN_PHRASE), texts)
        assertEquals(listOf(ResponseDispatcher.LOCAL_UNKNOWN_PHRASE), spoken)
    }
}
