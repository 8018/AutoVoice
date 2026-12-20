package com.autovoice.server.gateway;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;

import static com.autovoice.server.gateway.OutboundFrame.Result;

/** One instance per registered physical connection. Never wrap a second buffered transport. */
final class ConnectionWriter {
    enum Admission { ACCEPTED, COALESCED, STALE, FULL, CLOSED }
    enum Cause { CLOSED, FULL, TIMEOUT, FAILURE }
    interface Transport {
        void send(OutboundFrame frame) throws Exception;
    }
    record Snapshot(long epoch, int frames, int bytes, boolean inFlight, boolean writerAlive, Cause cause) {}
    private record Entry(OutboundFrame frame, int bytes, long admitted) {}

    private final GatewayDrain drain;
    private final long epoch;
    private final int byteLimit;
    private final long timeout;
    private final LongSupplier clock;
    private final Transport transport;
    private final BiConsumer<ConnectionWriter, Cause> onClose;
    private final Thread writer;
    private final WriteWatchdog watchdog;
    private final ArrayDeque<Entry> queue = new ArrayDeque<>();
    private Entry active;
    private int bytes;
    private int outstandingReceipts;
    private boolean handingOff;
    private Cause cause;

    /** onClose runs once on its own thread. Compare-remove this instance before closing the socket. */
    ConnectionWriter(long epoch, int byteLimit, long timeoutMillis, LongSupplier nanoTime,
                     Transport transport, BiConsumer<ConnectionWriter, Cause> onClose) {
        this(epoch, byteLimit, timeoutMillis, nanoTime, transport, onClose, new GatewayDrain());
    }

    ConnectionWriter(long epoch, int byteLimit, long timeoutMillis, LongSupplier nanoTime,
                     Transport transport, BiConsumer<ConnectionWriter, Cause> onClose, GatewayDrain drain) {
        this.drain = drain;
        if (epoch <= 0 || byteLimit <= 0 || timeoutMillis <= 0) throw new IllegalArgumentException();
        this.epoch = epoch;
        this.byteLimit = Math.min(byteLimit, 4 * 1024 * 1024);
        timeout = TimeUnit.MILLISECONDS.toNanos(Math.min(timeoutMillis, 10_000));
        clock = Objects.requireNonNull(nanoTime);
        this.transport = Objects.requireNonNull(transport);
        this.onClose = Objects.requireNonNull(onClose);
        writer = Thread.ofVirtual().name("gateway-writer").unstarted(this::drain);
        watchdog = new WriteWatchdog(this::checkDeadline);
        watchdog.start();
        writer.start();
    }

    // Called synchronously by the revoked frame's receipt, outside the queue lock.
    // The original remains active until we exchange its reservation for the new head.
    synchronized Admission replaceTerminal(OutboundFrame frame) {
        if (Thread.currentThread() != writer || !handingOff || active == null)
            throw new IllegalStateException();
        if (frame.epoch() != epoch || frame.turn() != active.frame.turn()) return Admission.STALE;
        if (checkDeadline() <= 0) return Admission.CLOSED;
        long size = frame.encodedBytes();
        int retained = bytes - active.bytes;
        if (size > byteLimit - retained) {
            invalidate(Cause.FULL);
            return Admission.FULL;
        }
        if (!drain.reserve()) return Admission.CLOSED;
        queue.addFirst(new Entry(frame.owned(), (int) size, active.admitted));
        bytes = retained + (int) size;
        active = null;
        outstandingReceipts++;
        return Admission.ACCEPTED;
    }

    Admission tryEnqueue(OutboundFrame frame) {
        if (frame.epoch() != epoch) return Admission.STALE;
        long size = frame.encodedBytes();
        Entry replaced = null;
        synchronized (this) {
            if (cause != null) return Admission.CLOSED;
            if (frame.replaceable()) {
                if (matches(active, frame) && active.frame.revision() >= frame.revision()) return Admission.STALE;
                for (Entry queued : queue) {
                    if (!matches(queued, frame)) continue;
                    if (queued.frame.revision() >= frame.revision()) return Admission.STALE;
                    replaced = queued;
                    break;
                }
            }
            int retained = bytes - (replaced == null ? 0 : replaced.bytes);
            if (size > byteLimit - retained || (replaced == null && frames() >= 256)) {
                if (!frame.replaceable()) invalidate(Cause.FULL);
                return Admission.FULL;
            }
            Entry entry = new Entry(frame.owned(), (int) size, clock.getAsLong());
            if (!drain.reserve()) return Admission.CLOSED;
            if (replaced != null) {
                Entry obsolete = replaced;
                queue.removeIf(item -> item == obsolete);
            }
            queue.addLast(entry);
            outstandingReceipts++;
            bytes = retained + entry.bytes;
            watchdog.headChanged();
            LockSupport.unpark(writer);
        }
        if (replaced == null) return Admission.ACCEPTED;
        complete(replaced, Result.COALESCED);
        return Admission.COALESCED;
    }

    private static boolean matches(Entry entry, OutboundFrame frame) {
        return entry != null && entry.frame.kind() == frame.kind() && entry.frame.turn() == frame.turn();
    }

    synchronized void invalidate(Cause reason) {
        if (cause != null) return;
        cause = Objects.requireNonNull(reason);
        var discarded = new ArrayDeque<>(queue);
        queue.clear();
        bytes = active == null ? 0 : active.bytes;
        watchdog.headChanged();
        LockSupport.unpark(writer);
        Thread.ofVirtual().name("gateway-writer-close").start(() -> onClose.accept(this, reason));
        if (!discarded.isEmpty()) {
            Thread.startVirtualThread(() -> discarded.forEach(entry -> complete(entry, Result.CLOSED)));
        }
    }

    // All frames share one timeout, so the oldest outstanding admission always expires first.
    synchronized long checkDeadline() {
        if (cause != null) return 0;
        Entry head = active == null ? queue.peekFirst() : active;
        if (head == null) return Long.MAX_VALUE;
        long remaining = timeout - (clock.getAsLong() - head.admitted);
        if (remaining <= 0) invalidate(Cause.TIMEOUT);
        return remaining;
    }

    private void drain() {
        for (;;) {
            Entry entry;
            synchronized (this) {
                if (checkDeadline() <= 0) return;
                active = entry = queue.pollFirst();
            }
            if (entry == null) {
                LockSupport.park();
                Thread.interrupted();
            } else {
                write(entry);
            }
        }
    }

    private void write(Entry entry) {
        Result result = Result.FAILED;
        try {
            var claim = Objects.requireNonNull(entry.frame.beforeWrite().claimForWrite());
            result = checkDeadline() <= 0 ? Result.CLOSED : switch (claim) {
                case FAIL_CONNECTION -> Result.FAILED;
                case DROP_STALE -> Result.STALE;
                case REPLACE_WITH_TERMINAL -> Result.REPLACE_WITH_TERMINAL;
                case SEND -> {
                    transport.send(entry.frame);
                    yield Result.WRITTEN;
                }
            };
        } catch (Exception failure) {
            result = Result.FAILED;
        } finally {
            synchronized (this) {
                if (checkDeadline() <= 0 && result == Result.WRITTEN) result = Result.FAILED;
                if (result == Result.FAILED) invalidate(Cause.FAILURE);
                handingOff = result == Result.REPLACE_WITH_TERMINAL;
                if (!handingOff) releaseActive();
            }
            complete(entry, result);
        }
    }

    private void releaseActive() {
        bytes -= active.bytes;
        active = null;
        watchdog.headChanged();
    }

    private void complete(Entry entry, Result result) {
        try {
            entry.frame.receipt().accept(result);
        } catch (RuntimeException failure) {
            invalidate(Cause.FAILURE);
        } finally {
            synchronized (this) {
                if (result == Result.REPLACE_WITH_TERMINAL) {
                    handingOff = false;
                    // Legacy peers can legitimately omit the replacement.
                    if (active == entry) releaseActive();
                }
                drain.received(result);
                if (--outstandingReceipts == 0) notifyAll();
            }
        }
    }

    // Includes replacement chains and asynchronous discard receipts. Stop producers
    // separately when a stable drain is required.
    synchronized boolean settled() {
        return outstandingReceipts == 0;
    }

    synchronized boolean awaitSettled(long duration, TimeUnit unit) throws InterruptedException {
        long deadline = System.nanoTime() + unit.toNanos(duration);
        while (!settled()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return false;
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        return true;
    }

    private int frames() {
        return queue.size() + (active == null ? 0 : 1);
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(epoch, frames(), bytes, active != null, writer.isAlive(), cause);
    }

    void join() throws InterruptedException {
        writer.join();
    }
}
