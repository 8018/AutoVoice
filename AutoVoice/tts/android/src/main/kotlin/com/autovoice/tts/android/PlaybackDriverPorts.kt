package com.autovoice.tts.android

import android.content.Context
import com.autovoice.voicecore.audio.RenderReferenceSink
import com.autovoice.voicecore.health.ComponentReporter
import kotlinx.coroutines.CoroutineScope

data class PlaybackDriverPorts(
    val context: Context,
    val scope: CoroutineScope,
    val render: RenderReferenceSink?,
    val events: (String, String, Map<String, Any?>) -> Unit,
    val playbackReporter: ComponentReporter,
    val referenceReporter: ComponentReporter,
)
