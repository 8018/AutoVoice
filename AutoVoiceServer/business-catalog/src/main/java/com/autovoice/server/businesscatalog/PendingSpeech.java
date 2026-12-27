package com.autovoice.server.businesscatalog;

import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.contracts.Intent;

import java.util.ArrayList;
import java.util.List;

/**
 * One response, owned by a serialized stream. A later transcript or tool delta can
 * invalidate earlier PCM. Coalesce adjacent PCM so short deltas cannot exhaust the writer frame budget.
 */
public final class PendingSpeech {
    public static final int MAX_TEXT_LENGTH = 65_536;
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private final List<byte[]> chunks = new ArrayList<>();
    private static final int FRAME_BYTES = 24_000;
    private int parts;
    private int bytes;
    private String preview;
    private String snapshot = "";
    private final StringBuilder evidence = new StringBuilder();
    private String caption;
    private boolean denied;
    private boolean implicitReceipt;

    public void chunk(byte[] pcm) {
        if (denied || pcm.length == 0) return;
        if (pcm.length > MAX_BYTES - bytes || parts >= 8192)
            throw new IllegalStateException("audio response exceeded buffer");
        parts++;
        for (int offset = 0; offset < pcm.length;) {
            int position = bytes % FRAME_BYTES;
            if (position == 0) chunks.add(new byte[FRAME_BYTES]);
            int size = Math.min(pcm.length - offset, FRAME_BYTES - position);
            System.arraycopy(pcm, offset, chunks.getLast(), position, size);
            offset += size;
            bytes += size;
        }
    }

    public void text(String text, boolean last) {
        if (text == null || denied) return;
        if (text.length() > MAX_TEXT_LENGTH) throw new IllegalStateException("caption exceeded buffer");
        // Providers normally send cumulative previews. Keep only their suffix,
        // but check and join independent fragments before they can be overwritten.
        int offset = text.startsWith(snapshot) ? snapshot.length() : 0;
        if (offset == 0 && !snapshot.isEmpty()) {
            if (!permits(snapshot, null)) {
                deny();
                return;
            }
            implicitReceipt |= !ActionPolicy.permitsBeforeInput(snapshot);
        }
        if (text.length() - offset > MAX_TEXT_LENGTH - evidence.length()) {
            deny();
            return;
        }
        evidence.append(text, offset, text.length());
        snapshot = text;
        if (last) {
            caption = text;
            if (!permits(text, null)) deny();
        } else {
            // A partial assertion might grow into a question. Never emit it as a preview.
            preview = ActionPolicy.permitsBeforeInput(text) ? text : null;
        }
    }

    /** A forbidden tool or final caption invalidates all earlier speech for this response. */
    public void deny() { denied = true; }

    public boolean empty() {
        return bytes == 0 && evidence.isEmpty() && preview == null && caption == null && !denied;
    }

    public boolean permits(String speech, Intent intent) {
        return permits(speech, intent, ActionPolicy.NONE);
    }

    public boolean permits(String speech, Intent intent, ActionPolicy policy) {
        if (denied || (implicitReceipt && policy.windowInput())
                || (speech != null && speech.length() > MAX_TEXT_LENGTH)) return false;
        if (!ActionPolicy.NONE.permits(intent) || !policy.permitsOutput(intent, speech)) return false;
        if (evidence.isEmpty()) return true;
        if (speech != null && speech.startsWith(snapshot)) {
            return policy.permitsOutput(null, evidence + speech.substring(snapshot.length()));
        }
        return policy.permitsOutput(null, snapshot) && policy.permitsOutput(null, evidence.toString())
                && (speech == null || policy.permitsOutput(null, evidence.toString() + speech));
    }

    public void deliver(OnlineAudioSink sink, String speech, Intent intent, String asr) {
        if (!permits(speech, intent)) {
            sink.onComplete(ActionPolicy.CLARIFICATION, null, "");
            return;
        }
        if (preview != null) sink.onReplyText(preview, false);
        int remaining = bytes;
        for (byte[] chunk : chunks) {
            sink.onChunk(remaining < FRAME_BYTES ? java.util.Arrays.copyOf(chunk, remaining) : chunk);
            remaining -= FRAME_BYTES;
        }
        if (caption != null) sink.onReplyText(caption, true);
        sink.onComplete(speech, intent, asr);
    }
}
