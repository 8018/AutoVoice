package com.autovoice.business.api

/**
 * Domain-neutral sink for a streamed markdown document with optional final speech. The DM owns
 * task lifetime and identity; the composition root supplies the concrete transport.
 */
interface StreamingDocumentOutput {
    /** Null speech denotes progress, empty speech a terminal failure. */
    fun begin(recordId: String, publish: (markdown: String, speech: String?) -> Unit)
    fun cancel(recordId: String): String?
}
