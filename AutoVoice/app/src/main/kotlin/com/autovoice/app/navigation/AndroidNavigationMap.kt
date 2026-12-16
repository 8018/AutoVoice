package com.autovoice.app.navigation

import android.content.Context
import android.view.View
import com.autovoice.voicebusiness.navigation.MapStart
import com.autovoice.voicebusiness.navigation.MapActiveTrip
import com.autovoice.voicebusiness.navigation.MapTripIdentity
import com.autovoice.voicebusiness.navigation.NavigationMapPort
import com.autovoice.voicebusiness.navigation.NavigationTarget
import com.autovoice.voicebusiness.navigation.PendingMapStart

internal interface AndroidNavigationMap : NavigationMapPort {
    /** Release the UI and listeners without issuing an unverified stop. */
    fun detachForRecovery()
    fun detachForRecovery(active: MapActiveTrip?) = detachForRecovery()
    fun convertGps(point: NavigationTarget): NavigationTarget? = null
    fun createView(context: Context): View?
    fun resumeView(view: View)
    fun pauseView(view: View)
    fun releaseView(view: View)
}

internal interface MapStartJournal {
    fun read(): PendingMapStart?
    fun write(value: PendingMapStart?): Boolean
}

/** Persist before a physical call. A failed write cannot grant permission to call the SDK. */
internal class AndroidMapStartJournal(context: Context) : MapStartJournal {
    private val data by lazy { context.getSharedPreferences("pending-map-start", Context.MODE_PRIVATE) }

    override fun read(): PendingMapStart? {
        if (data.all.isEmpty()) return null
        fun id(key: String) = requireNotNull(data.getString(key, null)?.takeIf(String::isNotBlank))
        val start = MapStart(id("trip"), id("plan"), id("path"))
        val stopId = if (data.contains("stop")) id("stop") else null
        // A torn target must never look like a deferred stop authorized for any path.
        require(data.contains("revision") == data.contains("stopPath"))
        val target = if (data.contains("revision")) {
            requireNotNull(stopId)
            MapTripIdentity(start.tripId, data.getLong("revision", 0).also { require(it > 0) }, id("stopPath"))
        } else null
        return PendingMapStart(id("operation"), start, stopId, target)
    }

    override fun write(value: PendingMapStart?): Boolean {
        value?.stopTarget?.let { target ->
            if (value.stopId.isNullOrBlank() || target.tripId != value.start.tripId ||
                target.revision <= 0 || target.pathId.isBlank()) return false
        }
        val editor = data.edit().clear()
        if (value != null) {
            editor.putString("operation", value.operationId)
                .putString("trip", value.start.tripId)
                .putString("plan", value.start.planId)
                .putString("path", value.start.pathId)
                .putString("stop", value.stopId)
            value.stopTarget?.let { editor.putLong("revision", it.revision).putString("stopPath", it.pathId) }
        }
        return editor.commit()
    }
}
