package com.autovoice.voicebusiness.navigation

import com.autovoice.business.BusinessCommand
import com.autovoice.business.BusinessResult
import com.autovoice.business.DefaultBusinessHandler
import com.autovoice.business.vehicle.MockVehicleState
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.SlotValue
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class NavigationBusinessBoundaryTest {
    @Test fun oldCommandsCannotClaimBusinessActionsEvenWithACompleteDestination() {
        val handler = DefaultBusinessHandler(MockVehicleState())
        val slots = mapOf(
            "poiname" to SlotValue.StringValue("机场"),
            "lat" to SlotValue.Number(30.3),
            "lon" to SlotValue.Number(104.4),
        )
        for (op in listOf("navigate", "draft_trip", "preview_routes", "plan_route", "select",
            "choose_destination", "cancel_navigation", "stop_navigation")) {
            val intent = Intent("1.0", "navigation", op, slots, 1.0, "navigation.dialog")
            val command = BusinessCommand("turn", intent)
            assertNull(command.operationId, op)
            assertEquals(BusinessResult.Status.REJECTED, handler.handle(command).status)
        }
    }

    @Test fun destinationNameIsEncodedAndGpsIsExplicit() {
        val target = NavigationTarget("Airport T2&", 31.2, 121.5, NavigationCoordinateSystem.WGS84)
        assertEquals("androidamap://navi?sourceApplication=autovoice&poiname=Airport+T2%26&lat=31.2&lon=121.5&dev=1",
            NavigationHandoff.handoffUri(NavigationTrip(target)))
    }

    @Test fun multipleStopsKeepTheirOrderAndEscapeSeparators() {
        val trip = NavigationTrip(NavigationTarget("End", 30.3, 104.4),
            listOf(NavigationTarget("A|B", 31.1, 121.2), NavigationTarget("C", 31.3, 121.4)))
        assertEquals("amapuri://route/plan?sourceApplication=autovoice&dlat=30.3&dlon=104.4&dname=End" +
            "&vian=2&vialons=121.2|121.4&vialats=31.1|31.3&vianames=A%7CB|C&t=0&dev=0",
            NavigationHandoff.handoffUri(trip))
    }
}
