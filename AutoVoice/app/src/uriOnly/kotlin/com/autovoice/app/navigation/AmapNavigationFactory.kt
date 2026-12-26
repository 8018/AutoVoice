package com.autovoice.app.navigation

import android.content.Context
import com.autovoice.business.navigation.NavigationMapEvent

@Suppress("UNUSED_PARAMETER")
internal fun createAmapNavigation(
    context: Context,
    key: String,
    onEvent: (NavigationMapEvent) -> Unit,
): AndroidNavigationMap? = null
