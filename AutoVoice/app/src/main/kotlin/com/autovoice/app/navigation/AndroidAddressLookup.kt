package com.autovoice.app.navigation

import android.content.Context
import android.location.Geocoder
import com.autovoice.business.vehicle.VehiclePosition
import java.util.Locale

/** API 26–32 use the synchronous platform method on an I/O dispatcher. */
@Suppress("DEPRECATION")
internal fun Context.addressLines(position: VehiclePosition): List<String?> {
    if (!Geocoder.isPresent()) return emptyList()
    return Geocoder(this, Locale.getDefault())
        .getFromLocation(position.latitude, position.longitude, 1)
        .orEmpty().map { it.getAddressLine(0) }
}
