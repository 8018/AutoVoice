package com.autovoice.localcommandrules

import com.autovoice.voicecore.DeviceCommand
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.SlotValue

/**
 * 规则语义映射：离线命令词文本 → Canonical [Intent]。
 *
 * 规则表集中定义在 [DOMAIN_ALIASES]（领域别名）与 [INTENT_RULES]（意图规则），
 * 新增命令/领域只加表项，不改匹配逻辑。意图规则按声明顺序匹配，首个命中的生效。
 */
object LocalCommandRules {

    /** 本 NLU 的 source 标识（brief 约定：未命中 → [Intent.unknown]("rule.nlu")）。 */
    const val SOURCE = "rule.nlu"

    /** temperature 槽位名（与 shared/contracts 的 slots 命名对齐）。 */
    const val TEMPERATURE_SLOT = "temperature"

    /**
     * 领域别名表：命令文本包含别名 → 领域。
     * 能力分级（2026-08-15）：端侧命令词只负责车窗；空调归云端命令词。
     * 例："车窗"→window（车窗域）。
     */
    val DOMAIN_ALIASES: Map<String, String> = linkedMapOf(
        "车窗" to "window",
    )

    /**
     * 意图规则表：命中任一关键词即匹配该意图。
     * 能力分级：端侧只留车窗开关（power_on/power_off）；空调调温归云端命令词。
     */
    val INTENT_RULES: List<IntentRule> = listOf(
        IntentRule(intent = "power_on", keywords = setOf("打开")),
        IntentRule(intent = "power_off", keywords = setOf("关闭")),
    )

    /** 意图规则：任一关键词命中即匹配。 */
    data class IntentRule(
        val intent: String,
        val keywords: Set<String>,
        val extractNumber: Boolean = false,
    )

    /** 提取命令文本中的首个数字（支持小数）。 */
    private val NUMBER_REGEX = Regex("""\d+(\.\d+)?""")

    /** Closed offline grammar: exact phrases only, avoiding substring exits in normal requests. */
    val STOP_NAVIGATION_COMMANDS = DeviceCommand.STOP_NAVIGATION_COMMANDS

    private fun navigationStop(command: String, source: String): Intent? {
        val text = command.filterNot { it.isWhitespace() }.trimEnd('。', '！', '.', '!')
        if (text !in STOP_NAVIGATION_COMMANDS) return null
        return Intent("1.0", "navigation", "stop_navigation", emptyMap(), 1.0, source)
    }

    val EXIT_COMMANDS: Set<String> = linkedSetOf(
        "退出",
        "退下",
        "退出对话",
        "结束对话",
        "退出当前对话",
        "结束当前对话",
        "退出会话",
        "结束会话",
        "退出当前会话",
        "结束当前会话",
    )

    /**
     * 命令文本 → [Intent]。
     * 领域：首个命中的领域别名；意图：首个命中的意图规则；均未命中 → [Intent.unknown]([SOURCE])。
     */
    fun legacy(command: String): Intent {
        navigationStop(command, SOURCE)?.let { return it }
        if (normalizeControlPhrase(command) in EXIT_COMMANDS) {
            return Intent(
                schemaVersion = "1.0",
                domain = "conversation",
                intent = "exit_dialogue",
                slots = emptyMap(),
                confidence = 1.0,
                source = SOURCE,
            )
        }
        val domain = DOMAIN_ALIASES.entries
            .firstOrNull { (alias, _) -> command.contains(alias) }
            ?.value ?: return Intent.unknown(SOURCE)

        val rule = INTENT_RULES.firstOrNull { r -> r.keywords.any { command.contains(it) } }
            ?: return Intent.unknown(SOURCE)

        val slots = if (rule.extractNumber) {
            val number = NUMBER_REGEX.find(command)?.value?.toDoubleOrNull()
            if (number != null) mapOf(TEMPERATURE_SLOT to SlotValue.Number(number)) else emptyMap()
        } else {
            emptyMap()
        }

        return Intent(
            schemaVersion = "1.0",
            domain = domain,
            intent = rule.intent,
            slots = slots,
            confidence = 1.0,
            source = SOURCE,
        )
    }

    /** A veto only. Free-form speech cannot grant a local action or take priority over cloud NLU. */
    fun excludedDomains(text: String?): Set<String> =
        if (!text.isNullOrBlank() && '窗' !in text) setOf("window") else emptySet()

    /** SDK output may contain spaces or sentence punctuation; keep matching exact after normalization. */
    private fun normalizeControlPhrase(command: String): String = command
        .lowercase()
        .replace(Regex("[\\s，。！？、,.!?;；:：]"), "")
    /** Open free transcripts use only this closed whole-utterance command grammar. */
    fun strict(command: String): Intent {
        navigationStop(command, "rule.text")?.let { return it }
        val text = command.lowercase().filterNot { it.isWhitespace() }.replace(Regex("[。！.!]$"), "")
        if (text in EXIT_COMMANDS) return Intent("1.0","conversation","exit_dialogue",emptyMap(),1.0,"rule.text")
        for ((alias,domain) in DOMAIN_ALIASES) for (rule in INTENT_RULES) {
            if (rule.keywords.any { text == it + alias }) return Intent("1.0",domain,rule.intent,emptyMap(),1.0,"rule.text")
        }
        return Intent.unknown("rule.text")
    }

}
