package com.autovoice.app

import com.autovoice.dm.VoiceBusinessService
import com.autovoice.tts.TtsPlaybackOutput
import com.autovoice.voicecore.audio.RenderReferenceFrame
import com.autovoice.voicecore.audio.RenderReferenceSink
import java.util.concurrent.atomic.AtomicReference

/**
 * Typed late-binding coordinator replacing raw AtomicReference cycles in [AppVoiceAssembly].
 * Connects playback/render/gateway callbacks to the dialogue service once assembled.
 */
internal class VoiceSessionWiring {
    private val dialogueService = AtomicReference<VoiceBusinessService?>()
    private val renderSink = AtomicReference<RenderReferenceSink?>()
    private val playbackOutput = AtomicReference<TtsPlaybackOutput?>()

    val renderReferencePort: RenderReferenceSink = object : RenderReferenceSink {
        override fun acceptRender(frame: RenderReferenceFrame): Boolean =
            renderSink.get()?.acceptRender(frame) ?: false

        override fun invalidateRender(playbackId: Long) {
            renderSink.get()?.invalidateRender(playbackId)
        }
    }

    fun bindRenderSink(sink: RenderReferenceSink?) {
        renderSink.set(sink)
    }

    fun bindPlaybackOutput(output: TtsPlaybackOutput) {
        playbackOutput.set(output)
    }

    fun bindDialogueService(service: VoiceBusinessService) {
        dialogueService.set(service)
    }

    fun acceptPlaybackEvent(stage: String, level: String, payload: Map<String, Any?>) {
        playbackOutput.get()?.acceptPlaybackEvent(stage, level, payload)
    }

    fun isCurrentTurn(turnId: String): Boolean =
        dialogueService.get()?.conversation?.isCurrentRecord(turnId) == true

    fun onPlaybackLifecycle(turnId: String, stage: com.autovoice.tts.api.PlaybackStage) {
        dialogueService.get()?.onPlaybackLifecycle(turnId, stage)
    }

    fun onPlaybackEnded(turnId: String) {
        dialogueService.get()?.conversation?.onPlaybackEnded(turnId)
    }

    fun completeExternalStream(turnId: String, failed: Boolean) {
        dialogueService.get()?.completeExternalStream(turnId, failed = failed)
    }

    fun resetDialogue(afterReset: (() -> Unit)? = null) {
        val dm = dialogueService.get() ?: return
        if (afterReset != null) dm.resetDialogue(afterReset) else dm.resetDialogue()
    }

    fun exitCurrentDialogue() {
        dialogueService.get()?.exitCurrentDialogue()
    }
}
