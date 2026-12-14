package com.autovoice.app.navigation

/** Only explicit controls on the external AMap guidance screen are actionable. */
internal object AmapExitPolicy {
    const val PACKAGE = "com.autonavi.minimap"
    const val EXIT_ID = "$PACKAGE:id/hc_navi_exit_navi_btn"
    const val EXIT_DESCRIPTION = "退出导航按钮"

    fun exit(packageName: String?, id: String?, description: String?): Boolean =
        packageName == PACKAGE && (id == EXIT_ID || description == EXIT_DESCRIPTION)

    private val question = Regex("^(?:是否|确定要?|确认要?|您确定要?|您是否要?)?(?:退出|结束)(?:当前|本次)?导航[？?]?$")
    private val positive = setOf("退出导航", "结束导航", "确认退出", "确定退出", "退出", "结束", "确定", "确认")

    fun confirm(packageName: String?, prompt: String, label: String): Boolean =
        packageName == PACKAGE && question.matches(prompt.trim()) && label.trim() in positive
}
