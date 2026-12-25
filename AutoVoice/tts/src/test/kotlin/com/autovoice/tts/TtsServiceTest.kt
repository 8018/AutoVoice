package com.autovoice.tts
import com.autovoice.tts.api.*

import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.AudioStreamEnd
import com.autovoice.voicecore.StreamingAudioReply
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TtsServiceTest {
    @Test fun guideRevocationCancelsInFlightSynthesis() = runTest {
        var cancelled = false
        val output = createTtsOutput(TtsSynthesizer { _, _ ->
            try { kotlinx.coroutines.awaitCancellation() } finally { cancelled = true }
        }, null, TtsPlaybackDriver { _, _ -> error("late playback") }, backgroundScope, { true })
        output.narrate("guide","第一句。")
        runCurrent()
        output.narrate("guide",null)
        runCurrent()
        assertTrue(cancelled)
    }

    @Test fun guideSpeechAdvancesInOrderAndRevocationDropsPendingAudio() = runTest {
        val played = mutableListOf<PlaybackIdentity>()
        val requests = mutableListOf<String>()
        var stops = 0
        val output = createTtsOutput(TtsSynthesizer { text, _ ->
            requests += text
            AudioReply("audio/wav", ByteArray(684), text)
        }, null, object : TtsPlaybackDriver {
            override fun play(reply: AudioReply, identity: PlaybackIdentity) { played += identity }
            override fun stop() { stops++ }
        }, backgroundScope, { true })
        output.narrate("t","第一句。")
        output.narrate("t","第二句。")
        output.narrate("t","第三句。")
        runCurrent()
        assertEquals(listOf("第一句。"),requests)
        output.acceptPlaybackEvent("completed","info",played.single().payload())
        runCurrent()
        assertEquals(2,played.size)
        output.narrate("t",null)
        output.acceptPlaybackEvent("completed","info",played.last().payload())
        output.narrate("t","迟到。")
        runCurrent()
        assertEquals(listOf("第一句。","第二句。"),requests)
        assertEquals(1,stops)
        output.narrate("new","新一轮。")
        runCurrent()
        output.narrate("t",null)
        assertEquals(1,stops)
        assertEquals("new",played.last().turnId)
    }

    @Test fun safetyNeverEmitsBlockedPlayRequest() = runTest {
        val events = mutableListOf<String>()
        val output = createTtsOutput(
            synthesizer = TtsSynthesizer { _, _ -> null },
            cacheDir = null, driver = TtsPlaybackDriver { _, _ -> }, scope = this,
            isCurrentTurn = { true },
            events = TtsEventSink { _, _, payload -> events += payload.toString() },
        )
        output.speak("turn", "政治领袖")
        testScheduler.advanceUntilIdle()
        assertTrue(events.none { it.contains("政治领袖") })
        assertTrue(events.any { it.contains("不支持这个问题，换个别的吧。") })
    }

    @Test fun safetyChecksBeforeCacheAndTelemetry() = runTest {
        val seen = mutableListOf<String>()
        val events = mutableListOf<String>()
        val service = createTtsService({ text, _ ->
            seen.add(text)
            AudioReply("audio/wav", ByteArray(684), text)
        }, null) { _, _, payload -> events.add(payload.toString()) }
        service.audioFor("介绍政治领袖", "t1")
        service.audioFor("不支持这个问题，换个别的吧。", "t2")
        assertEquals(listOf("不支持这个问题，换个别的吧。"), seen)
        assertTrue(events.none { it.contains("政治领袖") })
    }

    @Test
    fun `completed stream is cached without playing the file a second time`() = runTest {
        var streams = 0
        var files = 0
        lateinit var output: TtsPlaybackOutput
        val pcm = ByteArray(640)
        val source = object : TtsSynthesizer {
            override suspend fun synthesize(text: String, turnId: String): AudioReply = error("unexpected fallback")
            override suspend fun synthesizeForPlayback(
                text: String, turnId: String, play: suspend (StreamingAudioReply) -> Unit,
            ): AudioReply {
                val parts = Channel<ByteArray>(1)
                parts.send(pcm)
                parts.close()
                play(StreamingAudioReply("audio/pcm", 16000, 1, "pcm_s16le", parts,
                    CompletableDeferred(AudioStreamEnd())))
                return AudioReply("audio/pcm", pcm, text)
            }
        }
        val driver = object : TtsPlaybackDriver {
            override fun play(reply: AudioReply, identity: PlaybackIdentity) {
                files++
                output.acceptPlaybackEvent("completed", "info", identity.payload())
            }
            override suspend fun playStream(reply: StreamingAudioReply, identity: PlaybackIdentity) {
                streams++
                output.acceptPlaybackEvent("start", "info", identity.payload())
                assertTrue(pcm.contentEquals(reply.chunks.receive()))
                output.acceptPlaybackEvent("completed", "info", identity.payload())
            }
        }
        output = createTtsOutput(source, null, driver, backgroundScope, { true })
        output.speak("first", "新闻")
        runCurrent()
        assertEquals(1, streams)
        assertEquals(0, files)
        output.speak("repeat", "新闻")
        runCurrent()
        assertEquals(1, streams)
        assertEquals(1, files)
    }

    @Test
    fun `long news can finish preparing after fifteen seconds without being discarded`() = runTest {
        val stages = mutableListOf<PlaybackStage>()
        lateinit var output: TtsPlaybackOutput
        output = createTtsOutput(
            synthesizer = TtsSynthesizer { _, _ ->
                kotlinx.coroutines.delay(14_900)
                AudioReply("audio/wav", ByteArray(1_581_934), "深圳新闻")
            },
            cacheDir = null,
            driver = TtsPlaybackDriver { _, id ->
                backgroundScope.launch {
                    kotlinx.coroutines.delay(500)
                    output.acceptPlaybackEvent("start", "info", id.payload())
                }
            },
            scope = backgroundScope,
            isCurrentTurn = { true },
            onPlaybackStage = { _, stage -> stages += stage },
        )
        output.speak("news", "深圳新闻")
        advanceTimeBy(15_500)
        assertEquals(listOf(PlaybackStage.STARTED), stages)
        output.stop()
    }

    @Test
    fun `only current playback can change speaking state`() = runTest {
        val played = mutableListOf<PlaybackIdentity>()
        val output = createTtsOutput(
            synthesizer = TtsSynthesizer { _, _ -> null },
            cacheDir = null,
            driver = TtsPlaybackDriver { _, identity -> played += identity },
            scope = this,
            isCurrentTurn = { true },
        )
        val audio = AudioReply("audio/pcm", byteArrayOf(1), "hi")
        output.play("turn", audio)
        val old = played.single()
        assertEquals(false, output.speaking.value)
        output.acceptPlaybackEvent("start", "info", old.payload())
        assertEquals(true, output.speaking.value)

        output.play("turn", audio)
        val current = played.last()
        assertEquals(false, output.speaking.value)
        output.acceptPlaybackEvent("start", "info", current.payload())
        output.acceptPlaybackEvent("completed", "info", old.payload())
        assertEquals(true, output.speaking.value)
        output.stop()
        output.acceptPlaybackEvent("start", "info", current.payload())
        assertEquals(false, output.speaking.value)
    }

    @Test
    fun `interruption event carries caller reason`() = runTest {
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()
        lateinit var output: TtsPlaybackOutput
        output = createTtsOutput(
            synthesizer = TtsSynthesizer { _, _ -> null },
            cacheDir = null,
            driver = object : TtsPlaybackDriver {
                override fun play(reply: AudioReply, identity: PlaybackIdentity) {
                    output.acceptPlaybackEvent("start", "info", identity.payload())
                }
            },
            scope = this,
            isCurrentTurn = { true },
            events = TtsEventSink { event, _, payload -> events += event to payload },
        )
        output.play("turn", AudioReply("audio/pcm", byteArrayOf(1), "hello"))
        output.stop(PlaybackInterruptionReason.NEW_TURN)
        assertEquals(
            PlaybackInterruptionReason.NEW_TURN.wire,
            events.last { it.first == "tts_play_interrupted" }.second["reason"],
        )
    }

    @Test
    fun `interruption payload distinguishes user barge in from system preemption`() = runTest {
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()
        lateinit var output: TtsPlaybackOutput
        output = createTtsOutput(
            synthesizer = TtsSynthesizer { _, _ -> null },
            cacheDir = null,
            driver = object : TtsPlaybackDriver {
                override fun play(reply: AudioReply, identity: PlaybackIdentity) {
                    output.acceptPlaybackEvent("start", "info", identity.payload())
                }
            },
            scope = this,
            isCurrentTurn = { true },
            events = TtsEventSink { event, _, payload -> events += event to payload },
        )
        val audio = AudioReply("audio/pcm", byteArrayOf(1), "hello")
        output.play("turn", audio)
        output.stop(PlaybackInterruptionReason.NEW_TURN)
        assertEquals(
            "user_barge_in",
            events.last { it.first == "tts_play_interrupted" }.second["bargeInType"],
        )
        output.play("turn", audio)
        output.stop(PlaybackInterruptionReason.INTERACTION_CLOSED)
        assertEquals(
            "system_preempted",
            events.last { it.first == "tts_play_interrupted" }.second["bargeInType"],
        )
    }

    @Test
    fun `output that never starts fails within preparation deadline`() = runTest {
        val stages = mutableListOf<PlaybackStage>()
        val output = createTtsOutput(
            synthesizer = TtsSynthesizer { _, _ -> null },
            cacheDir = null,
            driver = TtsPlaybackDriver { _, _ -> },
            scope = this,
            isCurrentTurn = { true },
            onPlaybackStage = { _, stage -> stages += stage },
            prepareTimeoutMs = 100,
        )
        output.play("turn", AudioReply("audio/pcm", byteArrayOf(1), "hi"))
        advanceTimeBy(99); runCurrent()
        assertTrue(stages.isEmpty())
        advanceTimeBy(1); runCurrent()
        assertEquals(listOf(PlaybackStage.FAILED), stages)
    }

    @Test
    fun `synthesis exception settles output as failed`() = runTest {
        val stages = mutableListOf<PlaybackStage>()
        val output = createTtsOutput(
            synthesizer = TtsSynthesizer { _, _ -> throw IllegalStateException("network failed") },
            cacheDir = null,
            driver = TtsPlaybackDriver { _, _ -> },
            scope = this,
            isCurrentTurn = { true },
            onPlaybackStage = { _, stage -> stages += stage },
        )
        output.speak("turn", "hello")
        runCurrent()
        assertEquals(listOf(PlaybackStage.FAILED), stages)
    }

    @Test
    fun `stream playback completion waits for semantic completion before settling`() = runTest {
        val stages = mutableListOf<PlaybackStage>()
        val order = mutableListOf<String>()
        val end = CompletableDeferred<AudioStreamEnd>()
        lateinit var output: TtsPlaybackOutput
        output = createTtsOutput(
            synthesizer = TtsSynthesizer { _, _ -> null },
            cacheDir = null,
            driver = object : TtsPlaybackDriver {
                override fun play(reply: AudioReply, identity: PlaybackIdentity) = Unit
                override suspend fun playStream(reply: StreamingAudioReply, identity: PlaybackIdentity) {
                    output.acceptPlaybackEvent("start", "info", identity.payload())
                    output.acceptPlaybackEvent("completed", "info", identity.payload())
                }
            },
            scope = this,
            isCurrentTurn = { true },
            onPlaybackStage = { _, stage -> stages += stage; order += stage.name },
        )
        val chunks = Channel<ByteArray>(1).apply { close() }
        output.playStream("turn", StreamingAudioReply("audio/pcm", 24_000, 1, "pcm_s16le", chunks, end)) {
            order += "semantic"
        }
        runCurrent()
        assertEquals(listOf(PlaybackStage.STARTED), stages)
        assertEquals(false, output.speaking.value)
        end.complete(AudioStreamEnd("done", null, ""))
        runCurrent()
        assertEquals(listOf("STARTED", "semantic", "COMPLETED"), order)
    }

    @Test
    fun `stream failure overrides early playback completion`() = runTest {
        val stages = mutableListOf<PlaybackStage>()
        val end = CompletableDeferred<AudioStreamEnd>()
        lateinit var output: TtsPlaybackOutput
        output = createTtsOutput(
            synthesizer = TtsSynthesizer { _, _ -> null },
            cacheDir = null,
            driver = object : TtsPlaybackDriver {
                override fun play(reply: AudioReply, identity: PlaybackIdentity) = Unit
                override suspend fun playStream(reply: StreamingAudioReply, identity: PlaybackIdentity) {
                    output.acceptPlaybackEvent("start", "info", identity.payload())
                    output.acceptPlaybackEvent("completed", "info", identity.payload())
                }
            },
            scope = this,
            isCurrentTurn = { true },
            onPlaybackStage = { _, stage -> stages += stage },
        )
        val chunks = Channel<ByteArray>(1).apply { close() }
        output.playStream("turn", StreamingAudioReply("audio/pcm", 24_000, 1, "pcm_s16le", chunks, end)) {
            throw AssertionError("failed stream must not apply semantic end")
        }
        runCurrent()
        end.completeExceptionally(IllegalStateException("stream failed"))
        runCurrent()
        assertEquals(listOf(PlaybackStage.STARTED, PlaybackStage.FAILED), stages)
    }

    @Test
    fun `realtime stream plays only for its active chat generation and completes control`() = runTest {
        var generation = 1L
        val played = mutableListOf<PlaybackIdentity>()
        val completed = mutableListOf<AudioStreamEnd>()
        val output = createTtsOutput(
            synthesizer = TtsSynthesizer { _, _ -> null },
            cacheDir = null,
            driver = TtsPlaybackDriver { _, identity -> played += identity },
            scope = this,
            isCurrentTurn = { false },
            isCurrentRealtime = { it.generation == generation },
        )
        fun stream(): StreamingAudioReply {
            val chunks = Channel<ByteArray>(1).apply { close() }
            val end = CompletableDeferred<AudioStreamEnd>().apply {
                complete(AudioStreamEnd("再见", null, ""))
            }
            return StreamingAudioReply("audio/pcm", 24_000, 1, "pcm_s16le", chunks, end)
        }

        output.playRealtimeStream(RealtimePlaybackToken(1, "one"), stream()) { completed += it }
        runCurrent()
        assertEquals(listOf("chat:1:one"), played.map { it.turnId })
        assertEquals(listOf("再见"), completed.map { it.speakText })

        generation = 2
        output.playRealtimeStream(RealtimePlaybackToken(1, "late"), stream()) { completed += it }
        runCurrent()
        assertEquals(1, played.size)
        assertEquals(1, completed.size)
    }

    @Test
    fun `short synthesis and old short disk cache never become hits`(@org.junit.jupiter.api.io.TempDir dir: java.io.File) = runTest {
        var generated = 0
        val synth = TtsSynthesizer { text, _ ->
            generated++
            AudioReply("audio/pcm", ByteArray(if (generated == 1) 32 else 640), text)
        }
        val service = createTtsService(synth, dir)
        assertEquals(null, service.audioFor("สวัสดี", "1"))
        assertTrue(dir.listFiles()!!.isEmpty())
        assertEquals(640, service.audioFor("สวัสดี", "2")!!.data.size)
        dir.listFiles()!!.single { it.extension == "audio" }.writeBytes(ByteArray(32))
        assertEquals(640, createTtsService(synth, dir).audioFor("สวัสดี", "3")!!.data.size)
        assertEquals(640, createTtsService(synth, dir).audioFor("สวัสดี", "4")!!.data.size)
        assertEquals(3, generated)
    }

    @Test
    fun `generation is cached behind the service boundary`() = runTest {
        var generated = 0
        val service = createTtsService(
            synthesizer = TtsSynthesizer { text, _ ->
                generated++
                AudioReply("audio/wav", ByteArray(684), text)
            },
            cacheDir = null,
        )

        service.audioFor("hello", "turn-1")
        service.audioFor("hello", "turn-2")

        assertEquals(1, generated)
    }

    @Test
    fun `output owns generation cache and playback identity`() = runTest {
        var generated = 0
        val played = mutableListOf<Pair<AudioReply, PlaybackIdentity>>()
        val events = mutableListOf<String>()
        val output = createTtsOutput(
            synthesizer = TtsSynthesizer { text, _ ->
                generated++
                AudioReply("audio/wav", ByteArray(684), text)
            },
            cacheDir = null,
            driver = TtsPlaybackDriver { reply, identity ->
                played += reply to identity
            },
            scope = this,
            isCurrentTurn = { true },
            events = TtsEventSink { event, _, _ -> events += event },
        )

        output.speak("turn-1", "hello")
        testScheduler.advanceUntilIdle()
        output.speak("turn-2", "hello")
        testScheduler.advanceUntilIdle()

        assertEquals(1, generated)
        assertEquals(listOf("turn-1", "turn-2"), played.map { it.second.turnId })
        assertTrue("tts_cache_hit" in events)
    }
}
