package com.autovoice.voicebusiness.navigation

import com.autovoice.business.api.BusinessCommand
import com.autovoice.business.api.BusinessResult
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

    @Test fun replacementUsesTheEntireConfirmedSequenceAndRevertsToNaviAfterLastRemoval() {
        val end = NavigationTarget("终点 & 家", 30.3, 104.4)
        val stops = listOf("加油站+1", "学校|南门", "广场&vian=8", "超市#2").mapIndexed { index, name ->
            NavigationTarget(name, 30.0 + index, 104.0 + index)
        }
        val trip = NavigationTrip(end, stops)
        assertTrue(NavigationHandoff.canHandoff(trip))
        val route = NavigationHandoff.handoffUri(trip)
        val params = route.substringAfter('?').split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
        fun decoded(key: String) = params.getValue(key).split('|').map {
            java.net.URLDecoder.decode(it, Charsets.UTF_8.name())
        }
        assertEquals("4", params["vian"])
        assertEquals("0", params["dev"])
        assertEquals(stops.map { it.name }, decoded("vianames"))
        assertEquals(stops.map { it.latitude }, decoded("vialats").map { it.toDouble() })
        assertEquals(stops.map { it.longitude }, decoded("vialons").map { it.toDouble() })
        assertEquals(listOf(end.name), decoded("dname"))
        val single = NavigationHandoff.handoffUri(trip.copy(waypoints = emptyList()))
        assertTrue(single.startsWith("androidamap://navi?"))
        assertFalse(single.contains("vian="))
        assertEquals(end.name, java.net.URLDecoder.decode(single.substringAfter("poiname=").substringBefore('&'), "UTF-8"))
    }

    @Test fun unsupportedRoutesCannotSilentlyDropStopsOrMislabelGpsAsGcj() {
        val target = NavigationTarget("终点", 30.3, 104.4)
        val station = NavigationTarget("学校", 30.2, 104.3)
        val gps = NavigationCoordinateSystem.WGS84
        for (trip in listOf(
            NavigationTrip(target, List(5) { station.copy(latitude = 30.0 + it) }),
            NavigationTrip(target, listOf(station.copy(coordinateSystem = gps))),
            NavigationTrip(target.copy(coordinateSystem = gps), listOf(station)),
        )) {
            assertFalse(NavigationHandoff.canHandoff(trip))
            assertThrows(IllegalArgumentException::class.java) { NavigationHandoff.handoffUri(trip) }
        }
    }
}
