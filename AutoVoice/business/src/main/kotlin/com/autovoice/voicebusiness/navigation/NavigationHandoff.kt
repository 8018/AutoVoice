package com.autovoice.voicebusiness.navigation

import java.net.URLEncoder

/** Build the external map URI only after the effect owner authorizes a trip. */
object NavigationHandoff {
    private const val SOURCE_APPLICATION = "autovoice"

    // The route URI has one coordinate-system flag for every stop. A single-target
    // navi URI can represent GPS directly, but the ordered route uses dev=0.
    fun canHandoff(trip: NavigationTrip): Boolean = trip.waypoints.isEmpty() ||
        (trip.waypoints.size <= 4 && trip.destination.coordinateSystem == NavigationCoordinateSystem.GCJ02 &&
            trip.waypoints.all { it.coordinateSystem == NavigationCoordinateSystem.GCJ02 })

    fun handoffUri(trip: NavigationTrip): String {
        val snapshot = trip.copy(waypoints = trip.waypoints.toList())
        require(canHandoff(snapshot)) { "Unsupported external route" }
        val (target, waypoints) = snapshot
        return if (waypoints.isEmpty()) buildNaviUri(target.name, target.latitude, target.longitude,
            target.coordinateSystem == NavigationCoordinateSystem.WGS84)
        else buildRoutePlanUri(target.name, target.latitude, target.longitude, waypoints)
    }

    /** 单目的地高德导航 URI（spec §4.2）；poiname 经 URL 编码（中文/空格合法化）。 */
    private fun buildNaviUri(poiname: String, lat: Double, lon: Double, isGpsCoordinate: Boolean): String {
        val encoded = URLEncoder.encode(poiname, Charsets.UTF_8.name())
        val coordinateType = if (isGpsCoordinate) "&dev=1" else ""
        return "androidamap://navi?sourceApplication=$SOURCE_APPLICATION&poiname=$encoded&lat=$lat&lon=$lon$coordinateType"
    }

    /** 多目的地高德路线规划 URI（amapuri://route/plan，官方途经点协议）：
     *  终点 = 最终目的地（dlat/dlon/dname），途经 = waypoints（vian 数量 + vialons/vialats/vianames，
     *  `|` 分隔且数量一致），驾车 t=0，GCJ-02 无偏移 dev=0。 */
    private fun buildRoutePlanUri(poiname: String, lat: Double, lon: Double, waypoints: List<NavigationTarget>): String {
        val dname = URLEncoder.encode(poiname, Charsets.UTF_8.name())
        // 先对单个值编码、再以原始 | 连接（分隔符不编码，中文/空格经 encode 合法化）
        val vialons = waypoints.joinToString("|") { it.longitude.toString() }
        val vialats = waypoints.joinToString("|") { it.latitude.toString() }
        val vianames = waypoints.joinToString("|") {
            URLEncoder.encode(it.name, Charsets.UTF_8.name())
        }
        return "amapuri://route/plan?sourceApplication=$SOURCE_APPLICATION" +
                "&dlat=$lat&dlon=$lon&dname=$dname" +
                "&vian=${waypoints.size}&vialons=$vialons&vialats=$vialats&vianames=$vianames" +
                "&t=0&dev=0"
    }
}
