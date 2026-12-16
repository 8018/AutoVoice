package com.autovoice.app

import com.autovoice.navigation.*
import com.autovoice.voicebusiness.dialog.TaskIdentity
import com.autovoice.voicebusiness.navigation.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NavigationCoordinatePreparationTest {
    private val identity = TaskIdentity("turn", "task", 1)
    private val original = TripSnapshot(identity, Trip(Purpose.NAVIGATE, listOf(
        Place("school", "学校", Point(30.6, 104.0, Crs.GCJ02), "first"),
        Place("museum", "博物馆", Point(30.66, 104.09, Crs.WGS84), "second"),
        Place("airport", "机场", Point(30.31, 104.4, Crs.WGS84), "last"),
    ).map { Stop(it.id, it.name, listOf(it), it.id) }))

    @Test fun localConversionKeepsNamesOrderAndExistingMapCoordinates() {
        val converted = listOf(NavigationTarget("博物馆", 30.662, 104.095), NavigationTarget("机场", 30.312, 104.415))
        val conversions = mutableListOf<String>()
        val prep = TripPreparation({ null }, { it == identity }, { source ->
            conversions += source.name
            converted.single { it.name == source.name }
        })
        val ready = prep.prepareTrip(original) as Preparation.Ready
        assertEquals(listOf("博物馆", "机场"), conversions)
        assertEquals(NavigationTrip(converted.last(), listOf(NavigationTarget("学校", 30.6, 104.0), converted.first())),
            ready.trip)
    }

    @Test fun staleIncompleteOrNonGcjConversionCannotProduceAnExecutableTrip() {
        for (failure in listOf("stale", "missing", "wrong-crs")) {
            var current = identity
            val prep = TripPreparation({ null }, { it == current }, { source ->
                if (source.name == "博物馆") NavigationTarget("博物馆", 30.662, 104.095)
                else when (failure) {
                    "stale" -> {
                        current = identity.copy(revision = 2)
                        NavigationTarget("机场", 30.312, 104.415)
                    }
                    "missing" -> null
                    else -> source
                }
            })
            assertEquals(if (failure == "stale") Preparation.Changed else Preparation.Unsupported,
                prep.prepareTrip(original), failure)
        }
    }
}
