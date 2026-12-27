package com.autovoice.app

import com.autovoice.app.presentation.UiState
import com.autovoice.common.GatewayRealtimeChatChannel
import com.autovoice.common.GatewayProtocolSender
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.voiceengine.api.arbiter.DecisionSink
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertEquals
import com.autovoice.voiceengine.api.CaptureState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class GatewayRealtimeChatChannelTest {
    @Test fun failureBeforeFirstObservationEndsImmediatelyWithoutListening() = runTest {
        var reason: String? = null
        backgroundScope.launch {
            monitorChat(MutableStateFlow(CaptureState()), MutableStateFlow(false), 0,
                { currentTime * 1_000_000 }, { error("failed chat cannot listen") }, { reason = it })
        }
        runCurrent()
        assertTrue(reason!!.contains("中断"))
        assertEquals(0L, currentTime)
    }

    @Test fun chatBudgetIsIndependentOfOrdinaryWindow() = runTest {
        assertEquals(8_000L, windowPhase(UiState(recording = true), null).timeout)
        assertNull(windowPhase(UiState(recording = true, chatMode = true), null).timeout)
        val capture = MutableStateFlow(CaptureState(recording = true, chatMode = true))
        val playback = MutableStateFlow(false)
        var reason: String? = null
        backgroundScope.launch {
            monitorChat(capture, playback, 0, { currentTime * 1_000_000 }, { error("early ready") }, { reason = it })
        }
        advanceTimeBy(9_999)
        assertNull(reason)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(reason!!.contains("超时"))
    }

    @Test fun chatIdlePausesDuringPlaybackAndRestartsOnSpeech() = runTest {
        val capture = MutableStateFlow(CaptureState(recording = true, chatMode = true, chatReady = true))
        val playback = MutableStateFlow(false)
        var ended = 0
        backgroundScope.launch {
            monitorChat(capture, playback, 0, { currentTime * 1_000_000 }, {}, { ended++ })
        }
        advanceTimeBy(29_999)
        playback.value = true
        advanceTimeBy(40_000)
        playback.value = false
        advanceTimeBy(29_999)
        capture.value = capture.value.copy(chatActivity = 1)
        advanceTimeBy(29_999)
        assertEquals(0, ended)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, ended)
    }

    @Test
    fun `exit while connection is opening cannot rearm chat or accept old output`() = runBlocking {
        val http = OkHttpClient()
        val client = GatewayClient("ws://localhost:1/ws", http, Gson())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = speechBridgeFixture(client, DecisionSink {}, scope)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val chat = GatewayRealtimeChatChannel(
            client, bridge, GatewayProtocolSender(client), scope,
            ensureReady = { entered.complete(Unit); release.await() },
            sessionId = { "session" },
            onReply = { _, _, _ -> throw AssertionError("closed chat must not emit a reply") },
        )
        try {
            val opening = async { runCatching { chat.startRealtimeChat() } }
            entered.await()
            chat.finishRealtimeChat()
            release.complete(Unit)
            assertTrue(opening.await().exceptionOrNull() is CancellationException)
            assertFalse(chat.isCurrentOutput(1L))
        } finally {
            scope.cancel()
            client.disconnect()
            http.dispatcher.executorService.shutdown()
        }
    }
}
