package com.autovoice.business.dialog

/** Stateless meaning of a candidate-list utterance. It never validates task versions. */
enum class DialogActKind { SELECT, CONFIRM, DENY, CANCEL, DISMISS, REPEAT, NEW_REQUEST }

data class DialogAct(
    val kind: DialogActKind,
    val selectedIndex: Int? = null,
    val normalizedText: String = "",
)

/**
 * Pure text-to-intent classifier for candidate follow-ups. Moves the candidate grammar out of
 * Android UI code; DM remains the sole owner of task acceptance, version checks and state.
 */
object DialogActResolver {
    private val wake = Regex("^(?:小麦小麦|你好麦麦|你好小麦|你好飞飞|飞飞)[，,]?")
    private val ordinalNormalize = Regex(
        "(?:我要|我选|就选|就要|选择|选|就)?第?([一二三四五12345两])(?:个|家|条|站|项|号)吧?"
    )
    private val ordinalCommand = Regex("^(?:选|选择|去)?第?([一二三四五12345两])(?:个|家|条|站)?$")
    private val repeat = Regex(
        "(?:候选|地点|选项|站点)?(?:还有|有|都)?(?:哪些|哪几个|哪几家)(?:候选|地点|选项|站点)?(?:呢|啊)?" +
            "|(?:再说|重说|重复|再念|再播报)(?:一遍|一次)|没听清|怎么选|选哪个"
    )
    private val confirmations = setOf("好", "好的", "确认", "确认导航", "确认预览", "去这里", "导航去这里", "开始导航")
    private val denials = setOf("不对", "不是", "不要", "不去了", "不用了", "不用导航了", "不是这个")
    private val cancellations = setOf("取消", "取消导航", "取消行程", "放弃行程", "不用导航了")
    private val dismissals = setOf("退出对话", "结束这次语音对话", "退出语音", "关闭")
    private val digit = mapOf(
        "一" to 0, "二" to 1, "两" to 1, "三" to 2, "四" to 3, "五" to 4,
        "1" to 0, "2" to 1, "3" to 2, "4" to 3, "5" to 4,
    )

    fun normalizeCandidateAnswer(text: String): String {
        val body = text.replaceFirst(wake, "").trimEnd('？', '?')
        val match = ordinalNormalize.matchEntire(body) ?: return text
        return "第" + match.groupValues[1].replace("两", "二") + "个"
    }

    fun reminder(prompt: String, text: String): String? {
        val phrase = text.trimEnd('？', '?')
        return when {
            phrase.isBlank() -> ""
            wake.matches(phrase) || phrase in setOf("你好", "在吗", "小麦", "麦麦", "等一下", "稍等") ->
                "请说列表中的序号或地点名称"
            repeat.matches(phrase) -> prompt
            else -> null
        }
    }

    fun resolve(raw: String, optionCount: Int = 3): DialogAct {
        val text = raw.trim()
        val normalized = normalizeCandidateAnswer(text)
        ordinalCommand.matchEntire(normalized)?.let { match ->
            val index = digit[match.groupValues[1]]
            if (index != null) return DialogAct(DialogActKind.SELECT, index, normalized)
        }
        if (text in confirmations) return DialogAct(DialogActKind.CONFIRM, normalizedText = text)
        if (text in denials) return DialogAct(DialogActKind.DENY, normalizedText = text)
        if (text in cancellations) return DialogAct(DialogActKind.CANCEL, normalizedText = text)
        if (text in dismissals) return DialogAct(DialogActKind.DISMISS, normalizedText = text)
        if (repeat.matches(text.trimEnd('？', '?'))) return DialogAct(DialogActKind.REPEAT, normalizedText = text)
        return DialogAct(DialogActKind.NEW_REQUEST, normalizedText = text)
    }
}
