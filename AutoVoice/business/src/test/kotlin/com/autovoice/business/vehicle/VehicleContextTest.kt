package com.autovoice.business.vehicle

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class VehicleContextTest {
    @Test fun `vehicle context leaves unknown fields empty and accepts test injection`() {
        assertNull(VehicleContext().position)
        assertNull(VehicleContext().socPercent)
        val provider = VehicleContextProvider { VehicleContext(VehiclePosition(30.6, 104.0), 20.0) }
        assertEquals(20.0, provider.snapshot().socPercent)
        assertThrows(IllegalArgumentException::class.java) { VehiclePosition(Double.NaN, 104.0) }
        assertThrows(IllegalArgumentException::class.java) { VehicleContext(socPercent = 101.0) }
    }
}
