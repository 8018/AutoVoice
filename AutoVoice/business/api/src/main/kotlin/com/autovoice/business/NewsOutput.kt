package com.autovoice.business

interface NewsOutput {
    /** Null speech denotes progress, empty speech a terminal failure. */
    fun begin(turn: String, publish: (markdown: String, speech: String?) -> Unit)
    fun cancel(turn: String): String?
}
