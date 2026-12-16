package com.autovoice.app.navigation

import android.content.Context
import com.autovoice.voicebusiness.navigation.MapStart
import com.autovoice.voicebusiness.navigation.MapTripIdentity
import com.autovoice.voicebusiness.navigation.PendingMapStart
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class AndroidMapStartJournalTest {
    private val app = RuntimeEnvironment.getApplication()
    private val record = PendingMapStart("request", MapStart("trip", "plan", "path"))
    private val target = MapTripIdentity("trip", 2L, "rerouted")
    private fun journal() = AndroidMapStartJournal(app)

    @Test fun restoredStopRetainsItsExactRevisionUntilTheReceiptIsCleared() {
        val deferred = record.copy(stopId = "stop")
        for (next in listOf(record, deferred, deferred.copy(stopTarget = target), record, null)) {
            assertTrue(journal().write(next))
            assertEquals(next, journal().read())
        }
    }

    @Test fun invalidStopCannotReplaceThePreviouslySavedStart() {
        assertTrue(journal().write(record))
        assertFalse(journal().write(record.copy(stopTarget = target)))
        assertFalse(journal().write(record.copy(stopId = "stop", stopTarget = target.copy(tripId = "other"))))
        assertFalse(journal().write(record.copy(stopId = "stop", stopTarget = target.copy(revision = 0L))))
        assertEquals(record, journal().read())
    }

    @Test fun incompletePersistedTargetCannotBecomeADeferredStopOnTheNextRoute() {
        assertTrue(journal().write(record.copy(stopId = "stop", stopTarget = target)))
        val data = app.getSharedPreferences("pending-map-start", Context.MODE_PRIVATE)
        assertTrue(data.edit().remove("revision").commit())
        assertTrue(runCatching { journal().read() }.exceptionOrNull() is IllegalArgumentException)
    }
}
