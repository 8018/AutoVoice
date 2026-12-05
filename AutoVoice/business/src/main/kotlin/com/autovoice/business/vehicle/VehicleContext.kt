package com.autovoice.business.vehicle

data class VehiclePosition(val latitude: Double, val longitude: Double) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0)
        require(longitude.isFinite() && longitude in -180.0..180.0)
    }
}

/** Missing vehicle data stays unknown. Tests may inject a fixed context without overriding GPS. */
data class VehicleContext(val position: VehiclePosition? = null, val socPercent: Double? = null) {
    init { require(socPercent == null || (socPercent.isFinite() && socPercent in 0.0..100.0)) }
}

fun interface VehicleContextProvider { fun snapshot(): VehicleContext }
