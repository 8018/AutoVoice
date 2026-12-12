package com.autovoice.business.window

internal class WindowHandler(initialOpen: Boolean) {
    var isOpen = initialOpen
        private set

    fun power(open: Boolean): String {
        isOpen = open
        return if (open) "已为您打开车窗" else "已为您关闭车窗"
    }
}
