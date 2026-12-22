package com.autovoice.server.gateway;

import java.util.concurrent.ScheduledFuture;
import java.util.function.Consumer;

import static com.autovoice.server.gateway.OutboundFrame.Claim;

/** A single reply obligation, independent of the lifetime of news/travel output. */
final class TurnCompletion {
    static final String CAPABILITY = "turn_terminal_v1";
    enum Outcome { RESULT, ERROR, SUPERSEDED, CANCELLED, TIMED_OUT, DISCARDED }

    private final GatewayConnection connection;
    private final TurnRef ref;
    private final TurnOutputPermit permit;
    private final GatewayDownlink downlink;
    private final boolean addressable;
    private TurnDeadline deadline;
    private ScheduledFuture<?> timer;
    private boolean processing;
    private boolean streamOpen;
    private boolean headClaimed;
    private boolean rejected;
    private boolean chatEntry;
    private Outcome selected;
    private Outcome committed;
    private volatile OutboundFrame.Result receipt;

    TurnCompletion(GatewayConnection connection, TurnRef ref, TurnOutputPermit permit,
                   GatewayDownlink downlink, boolean legacy) {
        this.connection = connection;
        this.ref = ref;
        this.permit = permit;
        this.downlink = downlink;
        this.addressable = !legacy && ref.segmentId() != null;
    }

    void arm(TurnDeadline budget, ScheduledFuture<?> task) {
        synchronized (connection.turns) {
            deadline = budget;
            if (connection.closed || selected != null) task.cancel(false);
            else timer = task;
        }
    }

    void stopTimer() {
        synchronized (connection.turns) {
            if (timer != null) timer.cancel(false);
            timer = null;
        }
    }

    boolean awaitingCommit() {
        return addressable && pendingResult();
    }

    // Legacy starts can still have a segment for reply/error correlation.
    boolean pendingResult() {
        synchronized (connection.turns) {
            if (connection.closed || committed != null) return false;
            // A legacy peer gets no frame for a silent withdrawal.
            return selected == null || selected == Outcome.RESULT || selected == Outcome.ERROR
                    || selected == Outcome.TIMED_OUT && processing || connection.turnTerminal && addressable;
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
            return selected == null && !connection.closed && permit.allowsOutput()
                    && !expired();
        }
    }

    private boolean openStream() {
        synchronized (connection.turns) {
            if (streamOpen || !active()) return false;
            streamOpen = true;
            return true;
        }
    }

    void streamHead(Consumer<GatewayDownlink> send) {
        if (!openStream()) return;
        try {
            send.accept(downlink.guarded(connection.writer, this, () -> {
                synchronized (connection.turns) {
                    if (!contentAllowed()) return false;
                    headClaimed = true;
                    return true;
                }
            }));
        } catch (RuntimeException failure) {
            fail();
        }
    }

    void streamContent(Consumer<GatewayDownlink> send) {
        if (!active()) return;
        try {
            send.accept(downlink.guarded(connection.writer, this, this::contentAllowed));
        } catch (RuntimeException failure) {
            fail();
        }
    }

    boolean contentAllowed() {
        synchronized (connection.turns) {
            return committed == null && (selected == null || selected == Outcome.RESULT)
                    && !connection.closed && permit.allowsOutput() && !expired();
        }
    }

    void result(Consumer<GatewayDownlink> send) { select(Outcome.RESULT, send).run(); }
    void result(Consumer<GatewayDownlink> send, boolean entry) {
        Runnable delivery;
        synchronized (connection.turns) {
            if (selected != null) return;
            chatEntry = entry;
            delivery = select(Outcome.RESULT, send);
        }
        delivery.run();
    }

    void error(Consumer<GatewayDownlink> send) { select(Outcome.ERROR, send).run(); }
    // Local worker/input rejection retires the permit as part of its own cleanup.
    // The associated error still belongs to this request unless a newer turn wins.
    void reject(Consumer<GatewayDownlink> send) {
        Runnable delivery;
        synchronized (connection.turns) {
            if (selected != null) return;
            delivery = select(Outcome.ERROR, send);
            rejected = selected == Outcome.ERROR;
        }
        delivery.run();
    }

    void discard() { select(Outcome.DISCARDED, null).run(); }
    Runnable timeout() { return select(Outcome.TIMED_OUT, null); }

    private Outcome resolve(Outcome proposed) {
        if (permit.reason() == TurnOutputPermit.RevocationReason.SUPERSEDED
                || connection.turns.snapshot().highWater() > ref.order()) return Outcome.SUPERSEDED;
        if (rejected) return Outcome.ERROR;
        if (!permit.allowsOutput()) return Outcome.CANCELLED;
        return expired() ? Outcome.TIMED_OUT : proposed;
    }

    // The worker or writer can notice expiry before the alarm. Mark under turns,
    // but complete the revocation future only after leaving the monitor.
    private boolean markTimeout(Outcome choice) {
        return choice == Outcome.TIMED_OUT && permit.markRevoked(TurnOutputPermit.RevocationReason.CANCELLED);
    }

    private Runnable select(Outcome proposed, Consumer<GatewayDownlink> send) {
        synchronized (connection.turns) {
            if (selected != null || connection.closed) return () -> {};
            var owner = connection.owners.get(ref);
            if (owner == null || owner.completion() != this) return () -> {};
            selected = resolve(proposed);
            Outcome choice = selected;
            if (choice == Outcome.RESULT || choice == Outcome.ERROR)
                return () -> deliver(choice, send, false);
            boolean wake = markTimeout(choice);
            return () -> {
                if (wake) permit.wake();
                control(choice, false);
            };
        }
    }

    private void control(Outcome reason, boolean replacement) {
        var owner = connection.owners.get(ref);
        if (reason == Outcome.TIMED_OUT && processing && !streamOpen && owner != null) {
            deliver(reason, out -> out.sendReply(connection.session, SegmentPipeline.timeoutReply(),
                    ref.segmentId(), ref.requestId(), owner.context()), replacement);
        } else if (connection.turnTerminal && addressable) {
            deliver(reason, out -> out.sendTerminal(connection.session, ref, reason), replacement);
        } else if (reason == Outcome.TIMED_OUT && streamOpen && owner != null) {
            deliver(reason, out -> out.sendError(connection.session, owner.context(),
                    "ONLINE_STREAM_ABORTED", "online speech timed out", ref.segmentId()), replacement);
        } else if (streamOpen) {
            // The legacy peer owns a binary target only after we claim its head.
            synchronized (connection.turns) {
                if (!headClaimed) return;
            }
            fail();
        }
    }

    private Claim claim(Outcome choice) {
        synchronized (connection.turns) {
            if (connection.closed || committed != null || connection.writer.epoch != ref.epoch())
                return Claim.DROP_STALE;
            if (choice == Outcome.RESULT || choice == Outcome.ERROR) {
                selected = resolve(choice);
            } else if (choice == Outcome.TIMED_OUT && connection.turns.snapshot().highWater() > ref.order()) {
                selected = Outcome.SUPERSEDED;
            }
            if (selected == choice) {
                committed = choice;
                if (chatEntry && choice == Outcome.RESULT) connection.realtimeChat.writing(ref);
                return Claim.SEND;
            }
            if (!markTimeout(selected)) return Claim.REPLACE_WITH_TERMINAL;
        }
        permit.wake();
        return Claim.REPLACE_WITH_TERMINAL;
    }

    private void deliver(Outcome choice, Consumer<GatewayDownlink> send, boolean replacement) {
        if (connection.closed) return;
        try {
            send.accept(downlink.bind(connection.writer, this, () -> claim(choice), result -> {
                if (result == OutboundFrame.Result.REPLACE_WITH_TERMINAL) control(selected, true);
                else {
                    receipt = result;
                    if (chatEntry && choice == Outcome.RESULT) connection.realtimeChat.delivered(ref, result);
                }
            }, replacement));
        } catch (RuntimeException failure) {
            fail();
        }
    }

    OutboundFrame.Result receipt() { return receipt; }

    private void fail() {
        connection.writer.writer.invalidate(ConnectionWriter.Cause.FAILURE);
    }
}
