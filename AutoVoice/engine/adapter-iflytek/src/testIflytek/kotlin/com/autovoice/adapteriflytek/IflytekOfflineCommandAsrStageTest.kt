package com.autovoice.adapteriflytek

import com.autovoice.voicecore.health.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files

/**
 * 真实讯飞引擎（AIKit AEE，native + Android Context）无法在 JVM 单测中运行，
 * 这里只覆盖可 JVM 测试的部分：未配置时的明确报错、车控词表、FSA 命令词文件生成格式。
 * 真实引擎编译期由 :adapter-iflytek:assembleDebug 验证。
 */
class IflytekOfflineCommandAsrStageTest {

    @Test fun `native startup errors preserve numeric codes even when caller supplies a resource fallback`() {
        for ((operation, code) in listOf("IVW start" to 10005, "ESR engineInit" to 18601)) {
            val error = initializationError(ComponentInitializationException(operation, code), ErrorCode.RESOURCE_MISSING)
            assertEquals(ErrorCode.COMPONENT_RUNTIME_FAILED, error.code)
            assertEquals(code, error.vendorCode)
        }
        val missing = ComponentInitializationException(ComponentError(ErrorCode.RESOURCE_MISSING), "model absent")
        assertEquals(ComponentError(ErrorCode.RESOURCE_MISSING), initializationError(missing))
    }

    @Test
    fun `recognize without configured credentials throws clear error`() {
        val stage = IflytekOfflineCommandAsrStage(appId = "", apiKey = "", apiSecret = "")
        val ex = assertThrows(IllegalStateException::class.java) {
            stage.recognize(byteArrayOf(0, 1, 2, 3))
        }
        assertTrue(ex.message!!.contains("讯飞离线命令词 SDK 未配置，请切换 local.asr=iflytek.fake-cmd"))
    }

    @Test
    fun `command word list covers car control commands`() {
        val words = IflytekOfflineCommandAsrStage.COMMAND_WORDS
        assertTrue(words.contains("打开空调"))
        assertTrue(words.contains("关闭空调"))
        assertTrue(words.contains("打开车窗"))
        assertTrue(words.contains("关闭车窗"))
        assertTrue(words.containsAll(RuleNluProvider.EXIT_COMMANDS))
        assertTrue(words.containsAll(listOf("退出导航", "停止导航", "关闭导航", "结束导航")))
        // 温度枚举范围包含 16..30 度
        assertTrue(words.contains("空调调到24度"))
    }

    @Test
    fun `fsa content matches demo format and gbk roundtrip`() {
        val content = IflytekOfflineCommandAsrStage.fsaContent()
        assertTrue(content.startsWith("#FSA 1.0;\r\n"), "FSA 头格式与 demo 资源一致")
        assertTrue(content.contains("\r\n<esr>:"), "命令词行前缀")
        assertTrue(content.contains("打开空调|关闭空调"), "命令词按 | 分隔")
        assertTrue(content.contains("退出对话"), "退出对话必须进入离线 FSA")
        assertTrue(content.contains("退下"), "退下必须进入离线 FSA")
        assertTrue(content.endsWith(";\r\n"), "文件以分号结尾")
        // 引擎侧 FSA 为 GBK 编码（与 SDK 归档 resource/CNENESR/fsa/cn_fsa.txt 一致），保证编码可逆
        val gbk = Charset.forName("GBK")
        val bytes = content.toByteArray(gbk)
        assertEquals(content, String(bytes, gbk))
    }

    @Test
    fun `default fsa path follows official layout under CNENESR`() {
        // Task 54：readme 要求 resource/ 整体导入 workDir，fsa 在 CNENESR/fsa/ 下
        val stage = IflytekOfflineCommandAsrStage(appId = "a", apiKey = "b", apiSecret = "c")
        assertTrue(
            stage.fsaPath.startsWith("${IflytekOfflineCommandAsrStage.DEFAULT_WORK_DIR}CNENESR/fsa/"),
            "fsaPath 应对齐官方布局: ${stage.fsaPath}",
        )
    }

    @Test
    fun `stale fsa file is overwritten with command words`() {
        // Task 55：重推官方资源后残留 demo 词表（仅空调/电视），若不覆盖则车控词不识别
        val tmp = Files.createTempDirectory("fsa-stale-test").toFile()
        val fsaFile = File(tmp, "cn_fsa.txt")
        val gbk = Charset.forName("GBK")
        fsaFile.writeText(
            "#FSA 1.0;\r\n0\t1\t<esr>\r\n;\r\n<esr>:打开空调;",
            gbk,
        )
        val stage = IflytekOfflineCommandAsrStage(
            appId = "a", apiKey = "b", apiSecret = "c",
            fsaPath = fsaFile.absolutePath,
        )
        stage.ensureCommandWordFile()
        val written = fsaFile.readBytes().toString(gbk)
        assertEquals(IflytekOfflineCommandAsrStage.fsaContent(), written)
        assertTrue(written.contains("打开车窗"), "覆盖后应包含车控词（打开车窗）")
        tmp.deleteRecursively()
    }
}
