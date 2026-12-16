package com.autovoice.voicebusiness.navigation

enum class NavigationCoordinateSystem { GCJ02, WGS84 }

data class NavigationTarget(
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val coordinateSystem: NavigationCoordinateSystem = NavigationCoordinateSystem.GCJ02,
) {
    init {
        require(name.isNotBlank())
        require(latitude.isFinite() && latitude in -90.0..90.0)
        require(longitude.isFinite() && longitude in -180.0..180.0)
    }
}

data class NavigationTrip(
    val destination: NavigationTarget,
    val waypoints: List<NavigationTarget> = emptyList(),
)
