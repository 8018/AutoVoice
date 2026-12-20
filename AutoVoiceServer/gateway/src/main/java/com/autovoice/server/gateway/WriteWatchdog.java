package com.autovoice.server.gateway;

import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;

/** One independent timer per connection. No scheduled task per frame or dependency on send/close. */
final class WriteWatchdog {
    private final Thread timer;

    WriteWatchdog(LongSupplier checkDeadline) {
        timer = Thread.ofVirtual().name("gateway-write-watchdog").unstarted(() -> {
            for (;;) {
                long remaining = checkDeadline.getAsLong();
                if (remaining <= 0) return;
                LockSupport.parkNanos(remaining);
            }
        });
    }

    void start() {
        timer.start();
    }

    void headChanged() {
        LockSupport.unpark(timer);
    }
}
