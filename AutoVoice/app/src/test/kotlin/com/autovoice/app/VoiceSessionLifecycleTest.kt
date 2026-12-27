package com.autovoice.app

import com.autovoice.app.presentation.DemoMode
import android.app.Application
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.autovoice.voicecore.DecisionEntry
import com.autovoice.voicecore.DemoConfig
import com.autovoice.voiceengine.api.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceSessionLifecycleTest {
    private fun exercise(
        factory: VoiceSessionFactory,
        block: suspend TestScope.(MainViewModel) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val provider = viewModelFactory {
                initializer {
                    MainViewModel(Application(), factory) { _, asset, _, _ ->
                        DemoConfig.fromJson(File("src/${BuildConfig.FLAVOR}/assets", asset).readText())
                    }
                }
            }
            val model = ViewModelProvider(store, provider)[MainViewModel::class.java]
            runCurrent()
            block(model)
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test fun `document updates belong to the admitted turn and cannot reopen a completed reply`() {
        val factory = FakeVoiceSessionFactory()
        exercise(factory) { model ->
            val callbacks = factory.created.single().callbacks
            callbacks.onCommandAdmitted("first")
            callbacks.onDocumentReply("first", "partial", false)
            val claim = model.uiState.value.revealClaim
            assertNotNull(claim)
            callbacks.onDocumentReply("first", "complete", true)
            callbacks.onDocumentReply("first", "late", false)
            assertSame(claim, model.uiState.value.revealClaim)
            assertEquals("complete", model.uiState.value.lastReplyText)
            assertTrue(model.uiState.value.documentComplete)
            callbacks.onCommandAdmitted("second")
            callbacks.onDocumentReply("first", "obsolete", true)
            assertNull(model.uiState.value.lastReplyText)
            callbacks.onDocumentReply("second", "new", false)
            assertNotSame(claim, model.uiState.value.revealClaim)
            assertEquals("new", model.uiState.value.lastReplyText)
        }
    }

    @Test fun `switching zones and exiting retire the displayed turn even in the same engine session`() {
        val factory = FakeVoiceSessionFactory()
        exercise(factory) { model ->
            val callbacks = factory.created.single().callbacks
            for (id in listOf("zone", "exit", "close")) {
                callbacks.onCommandAdmitted(id)
                callbacks.onLocalRecognized("查询")
                callbacks.onDocumentReply(id, "之前的回复", false)
                when (id) {
                    "zone" -> model.selectSimulatedDoa(2)
                    "exit" -> callbacks.onDialogueExit()
                    else -> model.endAssistantInput()
                }
                callbacks.onDocumentReply(id, "迟到的回复", true)
                assertNull(model.uiState.value.lastRecognizedText)
                assertNull(model.uiState.value.lastReplyText)
                assertNull(model.uiState.value.admittedTurn)
            }
        }
    }

    @Test fun `replacement restores settings and ignores callbacks from the old session`() {
        val factory = FakeVoiceSessionFactory()
        exercise(factory) { model ->
            val first = factory.created.single()
            first.initialization!!.onInitialization(EngineInitSnapshot(1, EngineLifecycle.INITIALIZED))
            model.setMode(DemoMode.DEMO_FULL)
            runCurrent()
            assertEquals(1, factory.created.size)
            model.selectSimulatedDoa(3)
            model.setWeakNetwork(true)
            model.setMode(DemoMode.DEMO_OFFLINE)
            runCurrent()
            val next = factory.created.last()
            assertEquals(1, first.closes)
            assertNull(first.initialization)
            assertNull(first.recognition)
            assertEquals(3, next.zone)
            assertTrue(next.weak)
            next.callbacks.onReplyText("new")
            first.callbacks.onReplyText("stale")
            first.callbacks.onCloudPending(true)
            assertEquals("new", model.uiState.value.lastReplyText)
            assertFalse(model.uiState.value.cloudPending)
            next.submission = TextSubmission.BUSY
            assertFalse(model.submitText("测试"))
            assertNotNull(model.uiState.value.textInputError)
            next.submission = TextSubmission.ACCEPTED
            assertTrue(model.submitText("测试"))
            assertNull(model.uiState.value.textInputError)
        }
    }

    @Test fun `a superseded startup is closed before the requested session takes over`() {
        val gate = CompletableDeferred<Unit>()
        val factory = FakeVoiceSessionFactory()
        exercise(VoiceSessionFactory { request, callbacks ->
            factory.create(request, callbacks).also { gate.await() }
        }) { model ->
            model.setMode(DemoMode.DEMO_OFFLINE)
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf(1, 0), factory.created.map { it.closes })
            assertEquals(DemoMode.DEMO_OFFLINE, model.uiState.value.mode)
            assertNull(factory.created.first().recognition)
            assertNotNull(factory.created.last().recognition)
        }
    }

    @Test fun `only foreground wake and audio events affect the current interaction`() {
        val factory = FakeVoiceSessionFactory()
        exercise(factory) { model ->
            val session = factory.created.single()
            var keywords = 0
            model.onKeyword = { keywords++ }
            val listener = session.recognition!!
            val wake = RecognitionEvent.Wake(WakeEvent("你好飞飞", 1, "w"))
            session.callbacks.onLocalRecognized("之前的语音")
            session.callbacks.onReplyText("之前的回复")
            listener.onRecognition(EngineEvent(1, 1, wake))
            runCurrent()
            assertEquals(0, keywords)
            assertEquals("之前的回复", model.uiState.value.lastReplyText)

            model.onForeground()
            listener.onRecognition(EngineEvent(1, 2, wake))
            runCurrent()
            assertEquals(1, keywords)
            assertNull(model.uiState.value.lastRecognizedText)
            assertNull(model.uiState.value.lastReplyText)
            val capture = Capture("record", 1)
            listener.onRecognition(EngineEvent(1, 3, RecognitionEvent.Audio(CaptureEvent.Opened(capture))))
            runCurrent()
            assertTrue(model.uiState.value.speechDetected)
            listener.onRecognition(EngineEvent(1, 4, RecognitionEvent.Audio(CaptureEvent.Finalized(capture))))
            runCurrent()
            assertFalse(model.uiState.value.speechDetected)

            listener.onRecognition(EngineEvent(1, 5, wake))
            model.onBackground()
            runCurrent()
            assertEquals(1, keywords)
        }
    }

    @Test fun `cloud arbitration does not overwrite the last device race winner`() {
        exercise(FakeVoiceSessionFactory()) { model ->
            val entry = DecisionEntry("on-device", "cloud", "first", "u", 0)
            model.addDecision(entry)
            assertEquals("云端", model.uiState.value.lastWinner)
            model.addDecision(entry.copy(arbiter = "cloud", route = "local"))
            assertEquals("云端", model.uiState.value.lastWinner)
            model.addDecision(entry.copy(route = "local"))
            assertEquals("端侧", model.uiState.value.lastWinner)
        }
    }

    @Test fun `failed assembly permits retrying the same mode`() {
        var attempts = 0
        exercise(VoiceSessionFactory { _, callbacks ->
            check(++attempts > 1)
            FakeVoiceSession(callbacks)
        }) { model ->
            assertFalse(model.uiState.value.assemblyReady)
            assertFalse(model.submitText("测试"))
            model.setMode(DemoMode.DEMO_FULL)
            runCurrent()
            assertEquals(2, attempts)
            assertTrue(model.submitText("测试"))
        }
    }
}
