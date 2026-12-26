package com.autovoice.app.navigation

import android.content.Context
import android.content.pm.PackageManager
import android.view.View
import com.autovoice.business.navigation.*

internal class NavigationRuntime(
    main: NavigationDispatcher,
    hasLocation: () -> Boolean,
    createMap: ((NavigationMapEvent) -> Unit) -> AndroidNavigationMap?,
    key: String,
    position: () -> NavigationTarget?,
    refreshPosition: () -> Unit,
    publish: (NavigationRuntimeUi) -> Unit,
    captureOperationRecorder: () -> ((NavigationOperationSample) -> Unit)?,
    journal: MapStartJournal? = null,
) : NavigationMapCoordinator<AndroidNavigationMap>(
    main, hasLocation, createMap, key.isNotBlank(), position, refreshPosition, publish, captureOperationRecorder,
    journal, AndroidMapAssistance, ::formatNavigationEta, AndroidNavigationMap::convertGps,
    AndroidNavigationMap::detachForRecovery,
) {
    constructor(
        context: Context,
        key: String,
        position: () -> NavigationTarget?,
        refreshPosition: () -> Unit,
        publish: (NavigationRuntimeUi) -> Unit,
        captureOperationRecorder: () -> ((NavigationOperationSample) -> Unit)?,
    ) : this(
        AndroidNavigationDispatcher(),
        { context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED },
        { listener -> createAmapNavigation(context, key, listener) },
        key, position, refreshPosition, publish, captureOperationRecorder, AndroidMapStartJournal(context),
    )

    fun createMapView(context: Context): View? = runCatching { sdk?.createView(context) }.getOrNull()
    fun resumeMapView(view: View) { runCatching { sdk?.resumeView(view) } }
    fun pauseMapView(view: View) { runCatching { sdk?.pauseView(view) } }
    fun releaseMapView(view: View) { runCatching { sdk?.releaseView(view) } }

    companion object {
        fun distance(meters: Int) = formatNavigationDistance(meters)
        fun duration(seconds: Int) = formatNavigationDuration(seconds)
    }
}

private object AndroidMapAssistance : ExternalMapAssistance {
    override val enabled get() = AmapExitService.enabled.value
    override fun requestStart(stops: List<String>, restore: ExternalRouteRestore?, valid: () -> Boolean) =
        AmapExitService.requestStart(stops, restore, valid)
    override fun requestStop(currentTarget: () -> Boolean) = AmapExitService.requestStop(currentTarget)
}
