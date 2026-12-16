package com.autovoice.server.gateway;

import com.autovoice.server.safety.ContentSafety;

import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** Turn-scoped stream interceptor after semantic arbitration and client business admission. */
final class TravelDocumentInterceptor {
    private enum State { WAITING, STREAMING, CLOSED }
    private static final int MAX_CHARS = 24_000;
    private final BooleanSupplier permitted;
    @FunctionalInterface
    interface Forward { void send(String operation, String text, String speech); }
    private final Forward forward;
    private State state = State.WAITING;
    private final StringBuilder document = new StringBuilder();
    private int released;
    private String speechTail = "";
    private static final int CHUNK = 160;
    private static final int CONTEXT = 384;

    TravelDocumentInterceptor(BooleanSupplier permitted, BiConsumer<String, String> forward) {
        this(permitted, (op,text,speech) -> forward.accept(op,text));
    }

    TravelDocumentInterceptor(BooleanSupplier permitted, Forward forward) {
        this.permitted = permitted;
        this.forward = forward;
    }

    synchronized boolean accept(String operation, String text) {
        if (!permitted.getAsBoolean() || state == State.CLOSED || operation == null) return false;
        String body = text == null ? "" : text;
        switch (operation) {
            case "start" -> {
                if (state != State.WAITING) return false;
                state = State.STREAMING;
                body = "";
            }
            case "delta" -> {
                if (state != State.STREAMING || body.isEmpty() || body.length() > MAX_CHARS - document.length()) return false;
                document.append(body);
                return drain(false);
            }
            case "complete" -> {
                if (state != State.STREAMING) return false;
                String full = document.toString();
                if (ContentSafety.blocked("document", full) || blockedSpeech(full)) {
                    return reject();
                }
                if (!drain(true) || state == State.CLOSED) return false;
                state = State.CLOSED;
                body = "";
            }
            case "error" -> {
                state = State.CLOSED;
                if (ContentSafety.blocked("document", body)) body = ContentSafety.REFUSAL;
            }
            default -> { return false; }
        }
        forward.send(operation, body, "");
        return true;
    }

    private boolean reject() {
        state = State.CLOSED;
        if (permitted.getAsBoolean()) forward.send("error", ContentSafety.REFUSAL, "");
        return true;
    }

    private boolean drain(boolean last) {
        while (released < document.length()) {
            int limit = Math.min(released + CHUNK, document.length());
            // Coalesce sentences already received in the same provider callback, but
            // never wait for another callback once a complete sentence is available.
            int boundary = limit;
            while (boundary > released && "。！？!?\n".indexOf(document.charAt(boundary-1)) < 0) boundary--;
            int end = boundary > released ? boundary : limit;
            if (Character.isHighSurrogate(document.charAt(end-1))) end--;
            if (end == released) return last ? reject() : true;
            String history = document.substring(Math.max(0,released-CONTEXT),end);
            if (ContentSafety.blocked("document",history)) return reject();
            if (!last && boundary == released && end == document.length() && end-released < CHUNK) return true;
            String raw = document.substring(released,end);
            String speech = MarkdownSpeech.plainFragment(raw);
            String joined = speechTail + speech;
            if (blockedSpeech(history) || (!joined.equals(history)
                    && ContentSafety.blocked("document-speech",joined))) return reject();
            speechTail = joined.substring(Math.max(0,joined.length()-CONTEXT));
            if (!permitted.getAsBoolean()) return false;
            released = end;
            forward.send("delta",raw,speech);
        }
        return true;
    }

    private static boolean blockedSpeech(String full) {
        String speech = MarkdownSpeech.plain(full);
        return !speech.equals(full) && ContentSafety.blocked("document", speech);
    }
}
