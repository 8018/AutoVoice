package com.autovoice.business

class ChatModeController(private val applyChatMode: (Boolean) -> Boolean) {
    /** Business-mode ownership; capture and transport keep their own physical readiness state. */
    @Volatile private var chatMode = false

    val isChatMode: Boolean get() = chatMode

    /** Enter/exit the chat domain once; do not publish a mode the capture layer rejected. */
    @Synchronized
    fun setChatMode(enabled: Boolean): Boolean {
        if (chatMode == enabled) return false
        // A failed channel may already have released the microphone before the UI sees it.
        if (!applyChatMode(enabled) && enabled) return false
        chatMode = enabled
        return true
    }
}
