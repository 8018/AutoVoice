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
    private val timeout = Runnable { stopRefresh(); onStatus(if (snapshot() == null) LocationStatus.TIMED_OUT else LocationStatus.READY) }

    fun stopRefresh() {
        handler.removeCallbacks(timeout)
        listener?.let { current ->
            runCatching { (context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.removeUpdates(current) }
        }
        listener = null
    }

    /** Bounded foreground refresh; never delays speech or fabricates a default location. */
    @Suppress("DEPRECATION")
    fun refresh() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { refresh() }
            return
        }
        // Repeated VAD segments must not keep restarting the bounded location request.
        if (listener != null) return
        if (!hasPermission()) {
            onStatus(LocationStatus.PERMISSION_DENIED)
            return
        }
        if (snapshot() != null) { onStatus(LocationStatus.READY); return }
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        onStatus(LocationStatus.REFRESHING)
        val current = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (listener !== this) return
                if (usable(location)) { stopRefresh(); onStatus(LocationStatus.READY) }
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

    private fun usable(location: Location) = location.hasAccuracy() && LocationQuality.usable(
        (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000,
        location.accuracy,
    )
    fun snapshot(): Location? {
        if (!hasPermission()) return null
        return runCatching {
            val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            manager?.allProviders?.mapNotNull { provider ->
                runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
            }?.filter { usable(it) }?.maxByOrNull { it.elapsedRealtimeNanos }
                ?.takeIf { it.latitude in -90.0..90.0 && it.longitude in -180.0..180.0 }
        }.getOrNull()
    }
}
