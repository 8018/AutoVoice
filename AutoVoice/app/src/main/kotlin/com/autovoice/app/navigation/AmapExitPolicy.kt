package com.autovoice.app.navigation

/** Only explicit controls on the external AMap guidance screen are actionable. */
internal object AmapExitPolicy {
    const val PACKAGE = "com.autonavi.minimap"
    const val POSITIVE_ID = "$PACKAGE:id/hc_navi_exit_navi_bar_positive"
    const val EXIT_ID = "$PACKAGE:id/hc_navi_exit_navi_btn"
    const val EXIT_DESCRIPTION = "退出导航按钮"

    fun exit(packageName: String?, id: String?, description: String?): Boolean =
        packageName == PACKAGE && (id == EXIT_ID || description == EXIT_DESCRIPTION)

    /** Handler delays pause in deep sleep. Recheck elapsed time and the route before each tap. */
    class Authorization(private val issuedAt: Long, private val current: () -> Boolean) {
        fun valid(now: Long) = now - issuedAt in 0L until 8_500L && current()
    }

    enum class Stage { FIND, VERIFY, CONFIRMED }
    enum class Step { WAIT, EXIT, CONFIRM, GONE, FAILED }

    fun next(stage: Stage, expired: Boolean, foreground: Boolean, exit: Boolean,
             confirm: Boolean, outside: Boolean, observations: Int): Step = when {
        expired -> Step.FAILED
        !foreground -> Step.WAIT
        stage == Stage.FIND -> if (exit) Step.EXIT else Step.WAIT
        stage == Stage.VERIFY && confirm -> Step.CONFIRM
        outside && !exit && !confirm && observations >= 2 -> Step.GONE
        else -> Step.WAIT
    }

    fun positiveBar(packageName: String?, id: String?, label: String?): Boolean =
        packageName == PACKAGE && id == POSITIVE_ID && label?.trim() in setOf("退出导航", "关闭导航", "结束导航")

    fun closeLabel(packageName: String?, text: String?, description: String?): Boolean =
        packageName == PACKAGE && (text?.trim() == "关闭导航" || description?.trim() == "关闭导航")

    private val question = Regex("^(?:是否|确定要?|确认要?|您确定要?|您是否要?)?(?:退出|结束)(?:当前|本次)?导航[？?]?$")
    private val positive = setOf("退出导航", "结束导航", "确认退出", "确定退出", "退出", "结束", "确定", "确认")

    fun confirm(packageName: String?, prompt: String, label: String): Boolean =
        packageName == PACKAGE && question.matches(prompt.trim()) && label.trim() in positive
}
