package com.autovoice.business.navigation

import com.autovoice.navigation.Crs
import com.autovoice.navigation.Place
import com.autovoice.navigation.Point
import com.autovoice.navigation.Purpose
import com.autovoice.navigation.Stop
import com.autovoice.navigation.Trip
import kotlinx.coroutines.runBlocking

/** Exercise the same presentation, confirmation and evidence lookup as the application. */
internal class EditConfirmation(
    key: () -> String?,
    remaining: () -> NavigationTrip?,
    now: () -> Long,
    preview: (String, NavigationTrip, (String?) -> Unit) -> Unit,
    private val prepare: (InTripEditing.Ticket, EditEvidencePort) -> (suspend () -> String?),
    external: Boolean = false,
) {
    var panel: NavigationPanel? = null
        private set
    private var verify: (suspend () -> String?)? = null
    var failures = 0
        private set
    var onLookup: () -> Unit = {}
    var lookups = 0
        private set
    private val editor = InTripEditing(key, remaining, { value ->
        panel = value
        if (verify != null && value != null) failures++
    }, preview, { ticket ->
        check(verify == null)
        verify = prepare(ticket) { _, item ->
            lookups++
            onLookup()
            item.place.evidenceRef == "proof"
        }
    }, now, external = { external })

    fun add(point: NavigationTarget) {
        val offer = Trip(Purpose.SEARCH, listOf(Stop("stop", point.name, listOf(
            Place("place", point.name, Point(point.latitude, point.longitude, Crs.GCJ02), evidenceRef = "proof"),
        ))), queryRef = "query")
        editor.accept(editor.capture(), "添加${point.name}", offer)
    }

    fun confirm(present: Boolean = true) {
        val shown = requireNotNull(panel)
        if (present) check(editor.presented(shown))
        editor.click(shown, requireNotNull(shown.confirm))
    }

    fun verify() = runBlocking { verify?.invoke() }
}
