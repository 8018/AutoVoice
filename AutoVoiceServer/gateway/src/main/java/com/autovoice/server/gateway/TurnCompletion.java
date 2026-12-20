package com.autovoice.server.gateway;

import java.util.concurrent.ScheduledFuture;

/** A single reply obligation, independent of the lifetime of news/travel output. */
final class TurnCompletion {
    static final String CAPABILITY = "turn_terminal_v1";
    enum Outcome { RESULT, ERROR, SUPERSEDED, CANCELLED, TIMED_OUT, DISCARDED }

    private final GatewayConnection connection;
    private final TurnRef ref;
    private final TurnOutputPermit permit;
    private final GatewayDownlink downlink;
    private final Runnable failed;
    private final boolean addressable;
    private TurnDeadline deadline;
    private ScheduledFuture<?> timer;
    private boolean processing;
    private boolean streamOpen;
    private Outcome committed;

    TurnCompletion(GatewayConnection connection, TurnRef ref, TurnOutputPermit permit,
                   GatewayDownlink downlink, boolean legacy, Runnable failed) {
        this.connection = connection;
        this.ref = ref;
        this.permit = permit;
        this.downlink = downlink;
        this.failed = failed;
        this.addressable = !legacy && ref.segmentId() != null;
    }

    void arm(TurnDeadline budget, ScheduledFuture<?> task) {
        synchronized (connection.turns) {
            deadline = budget;
            if (connection.closed || committed != null) task.cancel(false);
            else timer = task;
        }
    }

    void stopTimer() {
        synchronized (connection.turns) {
            if (timer != null) timer.cancel(false);
            timer = null;
        }
    }

    boolean begin() {
        synchronized (connection.turns) {
            if (!active()) return false;
            processing = true;
            return true;
        }
    }

    boolean expired() {
        synchronized (connection.turns) {
            return deadline != null && deadline.remainingNanos() == 0;
        }
    }

    boolean active() {
        synchronized (connection.turns) {
            return committed == null && !connection.closed && permit.allowsOutput()
                    && !expired();
        }
    }

    boolean openStream() {
        synchronized (connection.turns) {
            if (streamOpen || !active()) return false;
            streamOpen = true;
            return true;
        }
    }

    void streamContent(Runnable send) {
        if (active()) deliver(send);
    }

    void result(Runnable send) { settle(Outcome.RESULT, send); }
    void error(Runnable send) { settle(Outcome.ERROR, send); }
    void discard() { settle(Outcome.DISCARDED, null); }

    // Selection and commit are adjacent with the synchronous downlink. T13 must move the
    // commit to writer admission immediately before transport, retaining this exact token
    // and rechecking revocation under turns. No I/O or future completion under that lock.
    private void settle(Outcome proposed, Runnable send) {
        select(proposed, send).run();
    }

    Runnable timeout() { return select(Outcome.TIMED_OUT, null); }

    private Runnable select(Outcome proposed, Runnable send) {
        Runnable delivery;
        synchronized (connection.turns) {
            if (committed != null || connection.closed) return () -> {};
            Outcome selected = proposed;
            if (permit.reason() == TurnOutputPermit.RevocationReason.SUPERSEDED) selected = Outcome.SUPERSEDED;
            else if (!permit.allowsOutput()) selected = Outcome.CANCELLED;
            else if (expired()) selected = Outcome.TIMED_OUT;
            var owner = connection.owners.get(ref);
            if (owner == null || owner.completion() != this) return () -> {};
            if (selected == Outcome.TIMED_OUT && processing && !streamOpen) {
                selected = Outcome.RESULT;
                delivery = () -> downlink.sendReply(connection.session,
                        SegmentPipeline.timeoutReply(),
                        ref.segmentId(), ref.requestId(), owner.context());
            } else if (selected == Outcome.RESULT || selected == Outcome.ERROR) {
                delivery = send;
            } else if (streamOpen && selected == Outcome.TIMED_OUT && !connection.turnTerminal) {
                selected = Outcome.ERROR;
                delivery = () -> downlink.sendError(connection.session, owner.context(),
                        "ONLINE_STREAM_ABORTED", "online speech timed out", ref.segmentId());
            } else if (connection.turnTerminal && addressable) {
                var reason = selected;
                delivery = () -> downlink.sendTerminal(connection.session, ref, reason);
            } else {
                // No unambiguous legacy abort frame for an interrupted binary stream.
                delivery = streamOpen ? failed : null;
            }
            committed = selected;
        }
        return () -> deliver(delivery);
    }

    private void deliver(Runnable delivery) {
        if (delivery == null || connection.closed) return;
        try {
            if (connection.session.isOpen()) {
                delivery.run();
                return;
            }
        } catch (RuntimeException failure) {
            // A committed result cannot be retried as a second terminal.
        }
        failed.run();
    }
}
