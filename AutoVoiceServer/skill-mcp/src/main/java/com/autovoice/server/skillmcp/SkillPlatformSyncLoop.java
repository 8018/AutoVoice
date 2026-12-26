package com.autovoice.server.skillmcp;

import java.util.concurrent.*;

/** Single flight for periodic and webhook refreshes. Shutdown never waits on a registry lock. */
final class SkillPlatformSyncLoop implements AutoCloseable {
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "skill-registry");
        thread.setDaemon(true);
        return thread;
    });
    private final long interval;
    private final Runnable refresh;
    private boolean started;

    SkillPlatformSyncLoop(long interval, Runnable refresh) {
        this.interval = interval > 0 ? interval : 600_000;
        this.refresh = refresh;
    }

    void start() { start(0); }

    void startDelayed() { start(interval); }

    private synchronized void start(long delay) {
        if (started || scheduler.isShutdown()) return;
        started = true;
        scheduler.scheduleWithFixedDelay(refresh, delay, interval, TimeUnit.MILLISECONDS);
    }

    synchronized void request() {
        if (!scheduler.isShutdown()) scheduler.execute(refresh);
    }

    @Override public synchronized void close() {
        scheduler.shutdownNow();
    }
}
