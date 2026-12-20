package com.autovoice.server.gateway;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

import static com.autovoice.server.gateway.TurnOutputPermit.RevocationReason.*;

/**
 * One instance per physical connection. Validate session, payload and subject-level text
 * deduplication before entering. Only the returned start may be submitted, after wake().
 * Keep the exact ref for provider callbacks, finish and scheduled cleanup.
 */
final class TurnAdmission<W> {
    enum Evidence { NONE, TURN_COMMIT, FINAL_ASR, TEXT }
    enum Outcome { CANCELLED, COMPLETE }
    enum Decision { REGISTERED, START, QUEUED, CONFIRMED, FINISHED, CLEANED, CLOSED,
        BUSY, INVALID, DUPLICATE, STALE }

    record Identity(long epoch, String utteranceId, String segmentId, String requestId) {}
    record Registration(Decision decision, TurnRef ref, TurnOutputPermit permit) {}
    record Snapshot(long lastOrder, long highWater, TurnRef recording, TurnRef processing,
                    TurnRef queued, boolean closed) {}
    record Slot<W>(TurnRef ref, TurnOutputPermit permit, W work) {}
    record Action(TurnRef ref, TurnOutputPermit permit) {}
    record Transition<W>(Decision decision, TurnRef ref, TurnOutputPermit permit, Slot<W> started,
                         List<Slot<W>> released, List<Action> actions) {
        W start() {
            return started == null ? null : started.work;
        }

        void wake() {
            for (Action action : actions) action.permit.wake();
        }
    }

    // Never evict an unexpired identity to make room for a new request.
    private static final int MAX_TRACKED = 4096;
    private static final long TTL = Duration.ofMinutes(2).toNanos();

    private final class Entry {
        final TurnRef ref;
        final TurnOutputPermit permit;
        W work;
        boolean reserved;
        boolean finished;
        long finishedAt;

        Entry(Identity id, long order) {
            ref = new TurnRef(epoch, id.utteranceId, id.segmentId, id.requestId, order);
            permit = new TurnOutputPermit(id.utteranceId, id.segmentId);
        }

        Slot<W> slot() {
            return new Slot<>(ref, permit, work);
        }

        Slot<W> release() {
            drain.released();
            var release = slot();
            work = null;
            return release;
        }

        void revoke(TurnOutputPermit.RevocationReason reason, List<Action> actions) {
            if (permit.markRevoked(reason)) actions.add(new Action(ref, permit));
        }
    }

    private final GatewayDrain drain;
    private final long epoch;
    private final LongSupplier nanoTime;
    private final List<Entry> entries = new ArrayList<>();
    private long lastOrder;
    private long highWater;
    private Entry recording;
    private Entry processing;
    private Entry queued;
    private boolean closed;

    TurnAdmission(long epoch) {
        this(epoch, System::nanoTime);
    }

    TurnAdmission(long epoch, LongSupplier nanoTime) {
        this(epoch, nanoTime, new GatewayDrain());
    }

    TurnAdmission(long epoch, LongSupplier nanoTime, GatewayDrain drain) {
        this.drain = drain;
        if (epoch <= 0) throw new IllegalArgumentException("epoch");
        this.epoch = epoch;
        this.nanoTime = Objects.requireNonNull(nanoTime);
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(lastOrder, highWater, ref(recording), ref(processing), ref(queued), closed);
    }

    private TurnRef ref(Entry entry) {
        return entry == null ? null : entry.ref;
    }

    private Entry find(TurnRef ref) {
        for (Entry entry : entries) if (entry.ref == ref) return entry;
        return null;
    }

    /** Wire commits must match both voice IDs. A missing segment is never a wildcard. */
    synchronized TurnRef lookup(Identity id) {
        if (id == null || id.epoch != epoch || blank(id.segmentId)) return null;
        for (Entry entry : entries) {
            var ref = entry.ref;
            if (!entry.finished && ref.utteranceId().equals(id.utteranceId)
                    && id.segmentId.equals(ref.segmentId())
                    && Objects.equals(id.requestId, ref.requestId())) return ref;
        }
        return null;
    }

    private static boolean blank(String id) {
        return id == null || id.isBlank();
    }

    private enum Input { VOICE, REPLACE, TEXT }

    /** Recording uses at most the one available candidate position, never starts work. */
    synchronized Registration register(Identity id) {
        var registration = allocate(id, Input.VOICE);
        if (registration.ref != null) recording = entries.getLast();
        return registration;
    }

    /** Validate before touching the current recording. A failed attempt consumes no order. */
    synchronized Transition<W> replaceCapture(Identity id) {
        var next = allocate(id, Input.REPLACE);
        if (next.ref == null) return unchanged(next.decision);
        var old = recording == null ? unchanged(Decision.STALE) : finish(recording.ref, Outcome.CANCELLED);
        recording = entries.getLast();
        return new Transition<>(next.decision, next.ref, next.permit, null, old.released, old.actions);
    }

    private Registration allocate(Identity id, Input input) {
        boolean text = input == Input.TEXT;
        boolean replace = input == Input.REPLACE;
        if (closed) return new Registration(Decision.CLOSED, null, null);
        if (id == null || id.epoch != epoch || blank(id.utteranceId)
                || (text ? blank(id.requestId) || blank(id.segmentId)
                         : id.requestId != null || id.segmentId != null && id.segmentId.isBlank())) {
            return new Registration(Decision.INVALID, null, null);
        }
        long order = 0;
        for (Entry entry : entries) {
            var old = entry.ref;
            if (text && id.requestId.equals(old.requestId())) {
                return new Registration(Decision.DUPLICATE, null, null);
            }
            if (!id.utteranceId.equals(old.utteranceId())) continue;
            if (text || old.requestId() != null || id.segmentId != null && id.segmentId.equals(old.segmentId())) {
                return new Registration(Decision.DUPLICATE, null, null);
            }
            order = old.order();
        }
        if (order != 0 && (order < highWater || replace && recording != null && order < recording.ref.order())) {
            return new Registration(Decision.STALE, null, null);
        }
        // Only formal early confirmation reserves the second slot against text.
        if (entries.size() >= MAX_TRACKED || queued != null
                || !replace && recording != null && (!text || processing != null && recording.reserved)) {
            return new Registration(Decision.BUSY, null, null);
        }
        var entry = new Entry(id, order == 0 ? ++lastOrder : order);
        drain.allocated();
        entries.add(entry);
        return new Registration(Decision.REGISTERED, entry.ref, entry.permit);
    }

    synchronized Transition<W> offerText(Identity id, W work) {
        if (work == null) return unchanged(Decision.INVALID);
        var registration = allocate(id, Input.TEXT);
        if (registration.ref == null) return unchanged(registration.decision);
        var change = offer(find(registration.ref), work, Evidence.TEXT);
        if (recording == null) return change;
        // The newer text has displaced an unfinished capture. No audio_end can reclaim it.
        var displaced = recording;
        recording = null;
        displaced.finished = true;
        displaced.finishedAt = nanoTime.getAsLong();
        return new Transition<>(change.decision, change.ref, change.permit, change.started,
                List.of(displaced.release()), change.actions);
    }

    /** Audio end transfers the recording position even if confirmation already happened. */
    synchronized Transition<W> offerAndConfirm(TurnRef ref, W work, Evidence evidence) {
        if (recording == null || recording.ref != ref || ref.order() < highWater) return unchanged(Decision.STALE);
        if (work == null || !validVoice(ref, evidence) && evidence != Evidence.NONE) return unchanged(Decision.INVALID);
        var entry = recording;
        recording = null;
        return offer(entry, work, evidence);
    }

    private Transition<W> offer(Entry entry, W work, Evidence evidence) {
        entry.work = work;
        boolean start = processing == null;
        if (start) processing = entry;
        else queued = entry;
        var actions = evidence == Evidence.NONE ? List.<Action>of() : advance(entry.ref);
        return new Transition<>(start ? Decision.START : Decision.QUEUED, entry.ref, entry.permit,
                start ? entry.slot() : null, List.of(), actions);
    }

    private boolean validVoice(TurnRef ref, Evidence evidence) {
        return ref.requestId() == null && (evidence == Evidence.FINAL_ASR
                || evidence == Evidence.TURN_COMMIT && ref.segmentId() != null);
    }

    synchronized Transition<W> confirm(TurnRef ref, Evidence evidence) {
        var entry = find(ref);
        if (entry == null || entry.finished || ref.order() < highWater) return unchanged(Decision.STALE);
        if (!validVoice(ref, evidence)) return unchanged(Decision.INVALID);
        if (ref.order() == highWater) return unchanged(Decision.DUPLICATE);
        if (entry == recording) entry.reserved = true;
        return new Transition<>(Decision.CONFIRMED, ref, entry.permit, null, List.of(), advance(ref));
    }

    private List<Action> advance(TurnRef ref) {
        if (ref.order() <= highWater) return List.of();
        highWater = ref.order();
        var actions = new ArrayList<Action>();
        for (Entry entry : entries) {
            if (entry.ref.order() < highWater) entry.revoke(SUPERSEDED, actions);
        }
        return List.copyOf(actions);
    }

    synchronized Transition<W> finish(TurnRef ref, Outcome outcome) {
        var entry = find(ref);
        if (entry == null || entry.finished) return unchanged(Decision.STALE);
        if (outcome == null) return unchanged(Decision.INVALID);
        var actions = new ArrayList<Action>();
        if (outcome == Outcome.CANCELLED) entry.revoke(CANCELLED, actions);
        entry.finished = true;
        entry.finishedAt = nanoTime.getAsLong();
        Slot<W> start = null;
        if (entry == recording) recording = null;
        else if (entry == queued) queued = null;
        else {
            processing = queued;
            queued = null;
            if (processing != null) start = processing.slot();
        }
        return new Transition<>(Decision.FINISHED, ref, entry.permit, start,
                List.of(entry.release()), List.copyOf(actions));
    }

    /** Schedule with the original ref after finish. A completed reply may still own a stream. */
    synchronized Transition<W> cleanup(TurnRef ref) {
        var entry = find(ref);
        if (entry == null || !entry.finished || nanoTime.getAsLong() - entry.finishedAt < TTL) {
            return unchanged(Decision.STALE);
        }
        entries.remove(entry);
        var actions = new ArrayList<Action>();
        entry.revoke(CANCELLED, actions);
        return new Transition<>(Decision.CLEANED, ref, entry.permit, null, List.of(), List.copyOf(actions));
    }

    synchronized Transition<W> close() {
        if (closed) return unchanged(Decision.CLOSED);
        closed = true;
        var actions = new ArrayList<Action>();
        var released = new ArrayList<Slot<W>>();
        for (Entry entry : entries) {
            entry.revoke(CONNECTION_CLOSED, actions);
            if (!entry.finished) released.add(entry.release());
        }
        entries.clear();
        recording = processing = queued = null;
        return new Transition<>(Decision.CLOSED, null, null, null, List.copyOf(released), List.copyOf(actions));
    }

    private Transition<W> unchanged(Decision decision) {
        return new Transition<>(decision, null, null, null, List.of(), List.of());
    }
}
