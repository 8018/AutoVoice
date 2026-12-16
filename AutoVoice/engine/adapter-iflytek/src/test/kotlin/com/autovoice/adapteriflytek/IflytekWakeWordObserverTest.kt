package com.autovoice.adapteriflytek

import com.iflytek.aikit.core.AiStatus
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class IflytekWakeWordObserverTest {
    @Test
    fun `closing an armed handle before its first audio still writes BEGIN END and ends exactly once`() {
        val statuses = mutableListOf<AiStatus>()
        var ends = 0
        val result = finishWakeSession(false, { statuses.add(it); 0 }, { ends++; 0 }, { _, _ -> })
        assertEquals(listOf(AiStatus.BEGIN, AiStatus.END), statuses)
        assertEquals(1, ends)
        assertEquals(0, result)
    }

    @Test
    fun `closing an active handle reports a failed tail write and still checks native end`() {
        val reports = mutableListOf<Int>()
        val statuses = mutableListOf<AiStatus>()
        val result = finishWakeSession(true, { statuses.add(it); 7 }, { 9 }, { _, code -> reports.add(code) })
        assertEquals(listOf(AiStatus.END), statuses)
        assertEquals(listOf(7, 9), reports)
        assertEquals(9, result)
    }

    @Test
    fun `default wake word and ability match delivered ivw sdk`() {
        assertEquals("小麦小麦", IflytekWakeWordObserver.DEFAULT_KEYWORD)
        val observer = IflytekWakeWordObserver("", "", "", onWake = {})
        assertEquals("0 0:800|0 1:800", observer.thresholds)
        for (word in listOf("小麦小麦", "你好麦麦")) {
            assertEquals(word, observer.matchedKeyword("""{"rlt":[{"keyword":"$word"}]}"""))
        }
        assertEquals("e867a88f2", IflytekWakeWordObserver.ABILITY_ID)
    }

    @Test
    fun `keyword file follows sdk custom text format`() {
        val dir = Files.createTempDirectory("autovoice-ivw").toFile()
        val observer = IflytekWakeWordObserver(
            appId = "app",
            apiKey = "key",
            apiSecret = "secret",
            workDir = dir.absolutePath,
            onWake = {},
        )

        observer.ensureKeywordFile()

        assertEquals(
            "小麦小麦;\n你好麦麦;\n",
            dir.resolve("ivw/keyword.txt").readText(Charsets.UTF_8),
        )
    }

    @Test
    fun `changing keyword removes generated sdk cache`() {
        val dir = Files.createTempDirectory("autovoice-ivw-cache").toFile()
        val ivwDir = dir.resolve("ivw").apply { mkdirs() }
        ivwDir.resolve("keyword.txt").writeText("小麦小麦;\n")
        val cache = ivwDir.resolve("keyword.bin").apply { writeBytes(byteArrayOf(1)) }
        val observer = IflytekWakeWordObserver(
            appId = "app",
            apiKey = "key",
            apiSecret = "secret",
            workDir = dir.absolutePath,
            onWake = {},
        )

        observer.ensureKeywordFile()

        assertEquals("小麦小麦;\n你好麦麦;\n", ivwDir.resolve("keyword.txt").readText())
        assertTrue(!cache.exists())
    }

    @Test
    fun `released observer ignores late SDK errors without retaining callbacks`() {
        var errors = 0
        val observer = IflytekWakeWordObserver("", "", "", onWake = {}, onError = { errors++ })
        val listener = observer.javaClass.getDeclaredField("listener").also { it.isAccessible = true }.get(observer) as com.iflytek.aikit.core.AiListener
        observer.close()
        listener.onError(0, 19, "private sdk text", null)
        assertEquals(0, errors)
    }

    @Test
    fun `required model list excludes demo audio and generated keyword cache`() {
        assertEquals(
            setOf("IVW_GRAM_1", "IVW_KEYWORD_1", "IVW_MLP_1", "IVW_FILLER_1"),
            IflytekWakeWordObserver.REQUIRED_MODELS.toSet(),
        )
        assertTrue(IflytekWakeWordObserver.REQUIRED_MODELS.none { it.contains("test", ignoreCase = true) })
    }
}
