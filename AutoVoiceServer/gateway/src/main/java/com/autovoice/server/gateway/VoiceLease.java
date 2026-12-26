package com.autovoice.server.gateway;

import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.AttemptTicket;
import com.autovoice.server.contracts.StageGate;

import com.autovoice.server.contracts.cost.DeviceIdentity;
import com.autovoice.server.contracts.invite.VoiceAccess;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** One transport. Never perform a database read on the shared timer or hold the admission lock for I/O. */
final class VoiceLease {
    private final VoiceAccess access;
    private final DeviceIdentity identity;
    private final Consumer<String> terminate;
    private final AtomicBoolean checking = new AtomicBoolean();
    private volatile long checked = System.nanoTime();
    private final ScheduledFuture<?> timer;
    private int prepaidBytes;

    VoiceLease(VoiceAccess access, DeviceIdentity identity, Consumer<String> terminate,
               ScheduledExecutorService scheduler) {
        this.access = access;
        this.identity = identity;
        this.terminate = terminate;
        timer = scheduler.scheduleAtFixedRate(this::tick, 500, 500, TimeUnit.MILLISECONDS);
    }

    DeviceIdentity identity() { return identity; }

    String owner() {
        return "invite:" + identity.memberId().length() + ":" + identity.memberId()
                + ":" + identity.deviceId() + ":" + identity.version();
    }

    void stop() {
        timer.cancel(false);
    }

    private void tick() {
        long now = System.nanoTime();
        if (now - checked >= TimeUnit.SECONDS.toNanos(2)) {
            Thread.startVirtualThread(() -> terminate.accept("ACCESS_UNAVAILABLE"));
        } else if (now - checked >= TimeUnit.MILLISECONDS.toNanos(800) && checking.compareAndSet(false, true)) {
            Thread.startVirtualThread(() -> {
                try {
                    if (access.active(identity)) checked = now;
                    else terminate.accept("DEVICE_REVOKED");
                } catch (RuntimeException unavailable) {
                    terminate.accept("ACCESS_UNAVAILABLE");
                } finally {
                    checking.set(false);
                }
            });
        }
    }

    boolean revalidate() {
        if (timer.isCancelled()) return false;
        try {
            if (access.active(identity)) return !timer.isCancelled();
            terminate.accept("DEVICE_REVOKED");
        } catch (RuntimeException unavailable) {
            terminate.accept("ACCESS_UNAVAILABLE");
        }
        return false;
    }

    AttemptTicket reserve(AttemptTicket.Reservation quote) {
        if (timer.isCancelled()) throw new StageGate.Revoked();
        String attempt = java.util.UUID.randomUUID().toString();
        VoiceAccess ledger = access; // never capture the socket in a late receipt
        String reason;
        try {
            if (!(quote instanceof CostLedger.Quote priced)) throw new StageGate.Revoked();
            if (ledger.reserve(identity, attempt, priced)) {
                if (timer.isCancelled()) throw new StageGate.Revoked();
                return receipt -> {
                    if (!(receipt instanceof CostLedger.Amount amount)) throw new StageGate.Revoked();
                    ledger.settle(attempt, amount);
                };
            }
            reason = ledger.active(identity) ? "QUOTA_EXCEEDED" : "DEVICE_REVOKED";
        } catch (StageGate.Revoked cancelled) {
            throw cancelled;
        } catch (RuntimeException unavailable) {
            reason = "ACCESS_UNAVAILABLE";
        }
        terminate.accept(reason);
        throw new StageGate.Revoked();
    }

    // Retain the fractional millisecond across segments and chat switches on this socket.
    synchronized boolean audio(int bytes) {
        long outstanding = (long) bytes - prepaidBytes;
        long millis = (outstanding + 31) / 32;
        if (millis > 0 && !charge(millis, 0)) return false;
        prepaidBytes = (int) (millis * 32 - outstanding);
        return !timer.isCancelled();
    }

    private boolean charge(long millis, long units) {
        if (timer.isCancelled()) return false;
        String reason;
        try {
            if (access.charge(identity, millis, units)) return !timer.isCancelled();
            reason = access.active(identity) ? "QUOTA_EXCEEDED" : "DEVICE_REVOKED";
        } catch (RuntimeException unavailable) {
            reason = "ACCESS_UNAVAILABLE";
        }
        terminate.accept(reason);
        return false;
    }
}
