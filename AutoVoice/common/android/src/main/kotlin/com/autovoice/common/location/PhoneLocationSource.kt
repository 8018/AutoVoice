package com.autovoice.common.location

import android.content.Context
import android.annotation.SuppressLint
import android.location.LocationManager
import android.location.Location
import android.location.LocationListener
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** Use monotonic age so clock changes cannot make a stale fix appear recent. */
object LocationQuality {
    fun usable(ageMs: Long, accuracyMeters: Float): Boolean =
        ageMs in 0..120_000 && accuracyMeters.isFinite() && accuracyMeters in 0f..500f
}

enum class LocationStatus { READY, PERMISSION_DENIED, REFRESHING, TIMED_OUT, UNAVAILABLE }

@SuppressLint("MissingPermission")
class PhoneLocationSource(
    private val context: Context,
    private val hasPermission: () -> Boolean,
    private val onStatus: (LocationStatus) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var listener: LocationListener? = null
    private var preciseRefresh = false
    private val timeout = Runnable {
        val fix = snapshot(preciseRefresh)
        stopRefresh()
        onStatus(if (fix == null) LocationStatus.TIMED_OUT else LocationStatus.READY)
    }

    fun stopRefresh() {
        handler.removeCallbacks(timeout)
        listener?.let { current ->
            runCatching { (context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.removeUpdates(current) }
        }
        listener = null
    }

    /** Bounded foreground refresh; never delays speech or fabricates a default location. */
    @Suppress("DEPRECATION")
    fun refresh(precise: Boolean = false) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { refresh(precise) }
            return
        }
        // Repeated VAD segments must not keep restarting the bounded location request.
        if (listener != null) {
            if (!precise || preciseRefresh) return
            stopRefresh()
        }
        preciseRefresh = precise
        if (!hasPermission()) {
            onStatus(LocationStatus.PERMISSION_DENIED)
            return
        }
        if (snapshot(precise) != null) { onStatus(LocationStatus.READY); return }
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        onStatus(LocationStatus.REFRESHING)
        val current = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (listener !== this) return
                if (usable(location, precise)) { stopRefresh(); onStatus(LocationStatus.READY) }
            }
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
            @Deprecated("Legacy Android callback")
            override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit
        }
        listener = current
        var requested = false
        for (provider in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)) {
            requested = runCatching {
                if (manager.isProviderEnabled(provider)) {
                    manager.requestLocationUpdates(provider, 1000L, 0f, current, Looper.getMainLooper())
                    true
                } else false
            }.getOrDefault(false) || requested
        }
        if (requested) handler.postDelayed(timeout, 8000L)
        else { stopRefresh(); onStatus(LocationStatus.UNAVAILABLE) }
    }

    private fun usable(location: Location, precise: Boolean) = location.hasAccuracy() &&
        (!precise || (location.accuracy <= 50f &&
            SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos in 0L..30_000_000_000L)) &&
        LocationQuality.usable(
        (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000,
        location.accuracy,
    )
    fun snapshot(precise: Boolean = false): Location? {
        if (!hasPermission()) return null
        return runCatching {
            val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            manager?.allProviders?.mapNotNull { provider ->
                runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
            }?.filter { usable(it, precise) }?.maxByOrNull { it.elapsedRealtimeNanos }
                ?.takeIf { it.latitude in -90.0..90.0 && it.longitude in -180.0..180.0 }
        }.getOrNull()
    }
}
