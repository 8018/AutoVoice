package com.autovoice.business.navigation

import com.autovoice.business.vehicle.VehiclePosition
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CurrentNavigationAddressTest {
    private val fix = VehiclePosition(31.1, 121.2)

    @Test fun firstLabelRetainsConfirmedGpsFix() {
        val resolver = CurrentNavigationAddress { listOf("  车站  ", "其他") }
        assertEquals(SavedNavigationPlace(NavigationTarget("车站", 31.1, 121.2), true), resolver.resolve(fix))
    }

    @Test fun missingOrFailedLookupDoesNotProduceAnAddress() {
        for (lines in listOf(emptyList(), listOf(null), listOf(" ", "其他"))) {
            assertNull(CurrentNavigationAddress { lines }.resolve(fix))
        }
        assertNull(CurrentNavigationAddress { error("coordinates") }.resolve(fix))
    }
}
