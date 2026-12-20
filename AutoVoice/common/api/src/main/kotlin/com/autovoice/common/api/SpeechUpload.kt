package com.autovoice.common.api

/** Wire operations for the upload associated with a single speech turn. */
interface SpeechUpload {
    fun beginStreamingTurn(utteranceId: String, inputAllowed: () -> Boolean = { true })
    fun appendStreamingAudio(pcm: ByteArray)
    fun finishStreamingTurn(utteranceId: String)
    fun cancelStreamingTurn(utteranceId: String)
    fun commitStreamingTurn(utteranceId: String)
    fun isInputFinalized(utteranceId: String): Boolean
}

/** One cloud submission. Carry in the coroutine context from commitText / submitTurn.
 * A capture has its own clock starting at finishStreamingTurn. */
class TurnWaitOwner(
    val startedNanos: Long = System.nanoTime(),
) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<TurnWaitOwner>

    private var retired = false
    private var listener: (() -> Unit)? = null

    val isRetired: Boolean get() = synchronized(this) { retired }

    fun retire() {
        val action = synchronized(this) {
            retired = true
            listener.also { listener = null }
        }
        action?.invoke()
    }

    fun onRetired(action: () -> Unit): AutoCloseable {
        val notify = synchronized(this) {
            check(listener == null)
            if (!retired) listener = action
            retired
        }
        if (notify) action()
        return AutoCloseable { synchronized(this) { if (listener === action) listener = null } }
    }
}

/** Silent business retirement. Never translate this into an upstream cancellation. */
class TurnRetired(val reason: String) : java.util.concurrent.CancellationException(reason)
