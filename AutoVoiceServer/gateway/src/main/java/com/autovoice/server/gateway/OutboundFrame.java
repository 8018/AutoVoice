package com.autovoice.server.gateway;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * Borrow binary input only until tryEnqueue returns. turn is the exact local request handle
 * (identity, never a wire ID). Higher revisions supersede queued updates of the same kind.
 * beforeWrite runs once outside the queue lock and may atomically claim a terminal token.
 * REPLACE_WITH_TERMINAL returns ownership to the receipt for a fresh, budgeted control submission.
 * Only accepted submissions get a receipt. Receivers must be nonblocking and reentrant.
 */
record OutboundFrame(long epoch, Kind kind, Object turn, long revision,
                     String text, byte[] binary, WriteGuard beforeWrite, Consumer<Result> receipt) {
    interface WriteGuard {
        Claim claimForWrite();
    }

    enum Claim { SEND, DROP_STALE, REPLACE_WITH_TERMINAL, FAIL_CONNECTION }

    enum Kind { PENDING, PARTIAL, STREAM_START, BINARY, STREAM_END, REPLY, CONTROL, ACK, CHAT, OTHER }
    enum Result { WRITTEN, REPLACE_WITH_TERMINAL, STALE, COALESCED, FAILED, CLOSED }

    OutboundFrame {
        Objects.requireNonNull(kind);
        Objects.requireNonNull(beforeWrite);
        Objects.requireNonNull(receipt);
        if (kind == Kind.PENDING || kind == Kind.PARTIAL) Objects.requireNonNull(turn);
        if ((kind == Kind.BINARY) != (binary != null) || (text == null) != (binary != null)) {
            throw new IllegalArgumentException("payload mismatch");
        }
    }

    static OutboundFrame binary(long epoch, byte[] data, WriteGuard beforeWrite, Consumer<Result> receipt) {
        return new OutboundFrame(epoch, Kind.BINARY, null, 0, null, data, beforeWrite, receipt);
    }

    boolean replaceable() {
        return kind == Kind.PENDING || kind == Kind.PARTIAL;
    }

    OutboundFrame owned() {
        return binary == null ? this : binary(epoch, binary.clone(), beforeWrite, receipt);
    }

    // Same replacement as String.getBytes(UTF_8) for unpaired surrogates, without a second buffer.
    long encodedBytes() {
        if (binary != null) return binary.length;
        long size = 0;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp < 128 || (cp >= 0xd800 && cp <= 0xdfff)) size++;
            else if (cp < 2048) size += 2;
            else size += cp < 65536 ? 3 : 4;
        }
        return size;
    }

    @Override public String toString() {
        return "OutboundFrame[epoch=" + epoch + ", kind=" + kind + "]";
    }
}
