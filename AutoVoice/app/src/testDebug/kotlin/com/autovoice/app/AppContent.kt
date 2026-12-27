package com.autovoice.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import com.autovoice.app.ui.LocalDisplayOptions

internal fun ComposeContentTestRule.setAppContent(content: @Composable () -> Unit) {
    setContent { CompositionLocalProvider(LocalDisplayOptions provides appDisplayOptions, content = content) }
}
