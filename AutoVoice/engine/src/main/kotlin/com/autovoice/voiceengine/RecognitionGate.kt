package com.autovoice.voiceengine

import com.autovoice.voiceengine.api.MONO_INPUT_ZONE

/** Each enabled input zone owns a distinct permit. Reopening a zone cannot revive its old audio. */
class RecognitionGate {
    private val permits = mutableMapOf<Int, InputPermit>()

    val recognitionEnabled: Boolean get() = synchronized(permits) { permits.isNotEmpty() }

    fun startRecognition(doa: Int = MONO_INPUT_ZONE): Boolean {
        require(doa > 0)
        return synchronized(permits) { permits.putIfAbsent(doa, InputPermit(doa)) == null }
    }

    fun restartRecognitionForWake(doa: Int): List<InputPermit> {
        require(doa > 0)
        return synchronized(permits) {
            val revoked = permits.values.toList()
            permits.clear()
            permits[doa] = InputPermit(doa)
            revoked
        }
    }

    fun stopRecognition(doa: Int = 0): Boolean = revokePermits(doa).isNotEmpty()

    internal fun revokePermits(doa: Int): List<InputPermit> {
        require(doa >= 0)
        return synchronized(permits) {
            if (doa == 0) permits.values.toList().also { permits.clear() } else listOfNotNull(permits.remove(doa))
        }
    }

    /** Serialize the final admission decision with stop and wake. No I/O or dispatch here. */
    internal fun <T> withPermitLock(block: () -> T): T = synchronized(permits, block)

    fun admitInput(doa: Int = MONO_INPUT_ZONE): InputPermit? = synchronized(permits) { permits[doa] }

    fun accepts(permit: InputPermit?): Boolean = synchronized(permits) {
        permit != null && permits[permit.doa] === permit
    }

    class InputPermit internal constructor(val doa: Int)
}
