package com.autovoice.common.api

/** Wire operations for the upload associated with a single speech turn. */
interface SpeechUpload {
    fun beginStreamingTurn(utteranceId: String, inputAllowed: () -> Boolean = { true })
    fun appendStreamingAudio(pcm: ByteArray)
    /** Seal PCM now. Only a successful cloud submission can outlive input revocation. */
    fun finishStreamingTurn(utteranceId: String, submitted: () -> Boolean)
    fun cancelStreamingTurn(utteranceId: String)
    fun commitStreamingTurn(utteranceId: String)
    fun isInputFinalized(utteranceId: String): Boolean
}

/** One cloud submission. Carry in the coroutine context from commitText / submitTurn.
 * A capture has its own clock starting at finishStreamingTurn. */
class TurnWaitOwner(
    val startedNanos: Long,
    val clockNanos: () -> Long,
) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    constructor(startedNanos: Long) : this(startedNanos, System::nanoTime)
    constructor(clockNanos: () -> Long = System::nanoTime) : this(clockNanos(), clockNanos)

    companion object Key : kotlin.coroutines.CoroutineContext.Key<TurnWaitOwner>

    fun remainingNanos(at: Long = clockNanos()): Long = 60_000_000_000L - (at - startedNanos)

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
