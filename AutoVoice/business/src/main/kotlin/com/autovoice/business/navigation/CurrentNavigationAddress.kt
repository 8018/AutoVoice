package com.autovoice.business.navigation

import com.autovoice.business.vehicle.VehiclePosition

/** Only the label comes from reverse geocoding. Keep the confirmed GPS fix unchanged. */
class CurrentNavigationAddress(private val lookup: (VehiclePosition) -> List<String?>) {
    fun resolve(position: VehiclePosition): SavedNavigationPlace? = try {
        lookup(position).firstOrNull()?.trim()?.takeIf(String::isNotEmpty)?.let { address ->
            SavedNavigationPlace(
                NavigationTarget(address, position.latitude, position.longitude),
                isGpsCoordinate = true,
            )
        }
    } catch (_: Exception) {
        // Lookup errors may contain precise coordinates.
        null
    }
}
