package com.autovoice.voicecore

/** Local grammar identities are independent of the priority assigned to each operation. */
enum class DeviceCommand(private val domain: String, private val action: String) {
    // BEGIN generated operations
    WINDOW_POWER_ON("window", "power_on"),
    WINDOW_POWER_OFF("window", "power_off"),
    CONVERSATION_EXIT_DIALOGUE("conversation", "exit_dialogue"),
    NAVIGATION_STOP_NAVIGATION("navigation", "stop_navigation");

    companion object {
        val STOP_NAVIGATION_COMMANDS = setOf("退出导航", "停止导航", "关闭导航", "结束导航")
    }
    // END generated operations

    fun matches(input: Intent): Boolean = input.domain == domain && input.intent == action
}
