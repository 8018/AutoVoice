package com.autovoice.app

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.location.Location
import android.location.LocationManager
import android.location.LocationManager.GPS_PROVIDER
import android.location.LocationManager.NETWORK_PROVIDER
import android.os.Looper
import android.os.SystemClock
import com.autovoice.business.vehicle.VehiclePosition
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class PhoneVehicleContextProviderTest {
    private val app = RuntimeEnvironment.getApplication()
    private val locations = shadowOf(app.getSystemService(LocationManager::class.java)!!)
    private val hints = mutableListOf<String?>()
    private val provider = PhoneVehicleContextProvider(app) { hints += it }

    @Test fun coarsePermissionAllowsAFreshFixAndRevocationHidesItEvenIfCached() {
        shadowOf(app).denyPermissions(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION)
        provider.refresh()
        assertTrue(hints.last()!!.contains("未授权定位"))
        shadowOf(app).grantPermissions(ACCESS_COARSE_LOCATION)
        locations.setProviderEnabled(NETWORK_PROVIDER, true)
        locations.simulateLocation(Location(NETWORK_PROVIDER).apply {
            latitude = 31.23
            longitude = 121.47
            accuracy = 120f
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
        provider.refresh()
        assertNull(hints.last())
        val startMs = System.currentTimeMillis()
        val position = requireNotNull(provider.snapshot().position)
        val endMs = System.currentTimeMillis()
        val fix = requireNotNull(position.phoneFix)
        assertEquals(VehiclePosition(31.23, 121.47, fix), position)
        assertEquals(120f, fix.accuracyMeters, 0f)
        assertTrue(fix.ageMs in 0L..120_000L)
        assertTrue(fix.capturedAtEpochMs + fix.ageMs in startMs..endMs)
        shadowOf(app).denyPermissions(ACCESS_COARSE_LOCATION)
        assertNull(provider.snapshot().position)
    }

    @Test fun refreshTimesOutOnceAndStoppingAnotherRefreshCancelsItsHint() {
        shadowOf(app).grantPermissions(ACCESS_FINE_LOCATION)
        locations.setProviderEnabled(GPS_PROVIDER, true)
        val main = shadowOf(Looper.getMainLooper())
        provider.refresh()
        assertTrue(hints.single()!!.contains("正在刷新"))
        main.idleFor(Duration.ofSeconds(5))
        provider.refresh()
        main.idleFor(Duration.ofSeconds(3))
        assertTrue(hints.last()!!.contains("未取得有效定位"))
        assertNull(provider.snapshot().position)

        provider.refresh()
        provider.stopRefresh()
        main.idleFor(Duration.ofSeconds(10))
        assertEquals(3, hints.size)
        assertTrue(hints.last()!!.contains("正在刷新"))
    }

    @Test fun lateFixAfterStopCannotCompleteTheNextRefresh() {
        shadowOf(app).grantPermissions(ACCESS_FINE_LOCATION)
        locations.setProviderEnabled(GPS_PROVIDER, true)
        provider.refresh()
        val stale = locations.getLocationUpdateListeners(GPS_PROVIDER).single()
        provider.stopRefresh()
        provider.refresh()
        val active = locations.getLocationUpdateListeners(GPS_PROVIDER).single()
        assertNotSame(stale, active)

        stale.onLocationChanged(Location(GPS_PROVIDER).apply {
            accuracy = 5f
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
        assertEquals(2, hints.size)
        assertSame(active, locations.getLocationUpdateListeners(GPS_PROVIDER).single())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
        assertEquals(3, hints.size)
        assertTrue(hints.last()!!.contains("未取得有效定位"))
        assertTrue(locations.getLocationUpdateListeners(GPS_PROVIDER).isEmpty())
    }

    @Test fun disabledProvidersShowAnImmediateHintInsteadOfInventingAPosition() {
        shadowOf(app).grantPermissions(ACCESS_FINE_LOCATION)
        locations.setProviderEnabled(GPS_PROVIDER, false)
        locations.setProviderEnabled(NETWORK_PROVIDER, false)
        provider.refresh()
        assertTrue(hints.last()!!.contains("系统定位"))
        assertNull(provider.snapshot().position)
    }
}
