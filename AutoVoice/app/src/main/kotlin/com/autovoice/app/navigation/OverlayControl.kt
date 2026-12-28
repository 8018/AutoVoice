package com.autovoice.app.navigation

internal fun interface OverlayControl {
    fun suspendForMap(): (() -> Unit)?
}

/** Both services run on the main thread. Each showing owns a distinct registration. */
internal class OverlayRegistry : OverlayControl {
    private class Registration(val control: OverlayControl)
    private var current: Registration? = null

    fun register(control: OverlayControl): () -> Unit {
        val registration = Registration(control)
        current = registration
        return { if (current === registration) current = null }
    }

    override fun suspendForMap(): (() -> Unit)? {
        val owner = current ?: return null
        val restore = owner.control.suspendForMap() ?: return null
        var restored = false
        return {
            if (!restored && current === owner) {
                restored = true
                restore()
            }
        }
    }
}

internal val mapOverlay = OverlayRegistry()
