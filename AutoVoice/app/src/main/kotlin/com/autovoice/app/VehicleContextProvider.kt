package com.autovoice.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import com.autovoice.business.vehicle.PhoneFix
import com.autovoice.business.vehicle.VehicleContext
import com.autovoice.business.vehicle.VehicleContextProvider
import com.autovoice.business.vehicle.VehiclePosition
import com.autovoice.common.location.LocationStatus
import com.autovoice.common.location.PhoneLocationSource

class PhoneVehicleContextProvider(
    context: Context,
    onStatus: (String?) -> Unit = {},
) : VehicleContextProvider {
    private val source = PhoneLocationSource(context, hasPermission = {
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }) { status ->
        onStatus(when (status) {
            LocationStatus.READY -> null
            LocationStatus.PERMISSION_DENIED -> "未授权定位，请开启定位权限，或在导航中说明城市"
            LocationStatus.REFRESHING -> "定位不可用或已过期，正在刷新…"
            LocationStatus.TIMED_OUT -> "未取得有效定位，请在导航中说明城市"
            LocationStatus.UNAVAILABLE -> "无法获取定位，请开启定位权限与系统定位，或说明城市"
        })
    }

    fun refresh(forSavedAddress: Boolean = false) = source.refresh(forSavedAddress)
    fun savedAddressPosition() = source.snapshot(precise = true)?.let { VehiclePosition(it.latitude, it.longitude) }
    fun routeOriginPosition() = savedAddressPosition()
    fun stopRefresh() = source.stopRefresh()
    override fun snapshot() = VehicleContext(position = source.snapshot()?.let {
        val age = (android.os.SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) / 1_000_000L
        if (!com.autovoice.common.location.LocationQuality.usable(age, it.accuracy)) return@let null
        VehiclePosition(it.latitude, it.longitude, PhoneFix(System.currentTimeMillis() - age, age, it.accuracy))
    })
}
