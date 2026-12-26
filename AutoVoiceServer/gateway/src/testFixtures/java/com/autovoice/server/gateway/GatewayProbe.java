package com.autovoice.server.gateway;

import com.autovoice.server.businesscatalog.speech.OperationSink;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.WebSocketSession;

import java.util.List;
import java.util.concurrent.*;

/** Live views of the actual connection, including after disconnection and replacement. */
public final class GatewayProbe {
    private final VoiceGatewayHandler gateway;
    private final GatewayConnection state;

    private GatewayProbe(VoiceGatewayHandler gateway, GatewayConnection state) {
        this.gateway = gateway;
        this.state = state;
    }

    public static GatewayProbe connection(VoiceGatewayHandler gateway, WebSocketSession socket) {
        var state = gateway.handshake().connection(socket);
        return state == null ? null : new GatewayProbe(gateway, state);
    }

    public String sessionId() { return state.ctx == null ? null : state.ctx.sessionId(); }
    public ExecutorService executor() { return state.connExecutor; }
    public boolean closed() { return state.closed; }
    public boolean independentEmpty() { return state.independent.isEmpty(); }
    public boolean beginIndependent(String key) { return state.beginIndependent(key) != null; }
    public boolean previewPending() { return state.routePreviewPending.get() != null; }
    public boolean hasAnonymous() { return state.anonymous != null; }
    public boolean hasCapture() { return state.capture != null; }
    public String captureSegmentId() { return state.capture.ref.segmentId(); }
    public int travelReadyCount() { return state.travelReady.size(); }
    public boolean travelReadyEmpty() { return state.travelReady.isEmpty(); }
    public boolean ownersEmpty() { return state.owners.isEmpty(); }
    public Owner firstOwner() { return new Owner(state.owners.values().iterator().next()); }

    public Snapshot snapshot() { return new Snapshot(state.turns.snapshot()); }

    public static final class Snapshot {
        private final TurnAdmission.Snapshot slots;

        private Snapshot(TurnAdmission.Snapshot slots) { this.slots = slots; }

        public boolean recording() { return slots.recording() != null; }
        public boolean processing() { return slots.processing() != null; }
        public boolean queued() { return slots.queued() != null; }
        public String processingSegmentId() { return slots.processing().segmentId(); }

        // Compare the full snapshot, including order counters and complete turn identities.
        @Override public boolean equals(Object other) {
            return other instanceof Snapshot that && slots.equals(that.slots);
        }
        @Override public int hashCode() { return slots.hashCode(); }
        @Override public String toString() { return slots.toString(); }
    }

    public record Deadline(long expiresAt, long remainingNanos) {}

    public static final class Owner {
        private final GatewayConnection.Owner owner;

        private Owner(GatewayConnection.Owner owner) { this.owner = owner; }

        public OperationSink.Authority operations() { return owner.operations(); }
        public CompletableFuture<String> revocation() { return owner.permit().revoked().thenApply(Enum::name); }
        public String revocationReason() { return String.valueOf(owner.permit().reason()); }
        public Deadline deadline() {
            var deadline = owner.operations().deadline();
            return new Deadline(deadline.expiresAt(), deadline.remainingNanos());
        }
    }

    public void schedulePreviousCleanup() {
        var retention = (GatewayTurnRetention) ReflectionTestUtils.getField(gateway.turnCoordinator(), "retention");
        retention.schedulePermitCleanup(state, new TurnRef(state.epoch, "previous", "s", null, 1));
    }

    public TravelReplay travelReplay(OperationSink.Travel travel) { return new TravelReplay(travel); }

    public final class TravelReplay implements AutoCloseable {
        private final ScheduledThreadPoolExecutor timer =
                (ScheduledThreadPoolExecutor) ReflectionTestUtils.getField(gateway, "scheduler");
        private final List<ScheduledFuture<?>> alarms = new CopyOnWriteArrayList<>();
        private final ScheduledThreadPoolExecutor observer;
        private final boolean prepared;

        private TravelReplay(OperationSink.Travel travel) {
            var permit = new TurnOutputPermit("travel", "s");
            var ops = new GatewayConnection.Operations(state);
            var ref = new TurnRef(state.epoch, "travel", "s", null, 2);
            var link = (GatewayDownlink) ReflectionTestUtils.getField(gateway, "downlink");
            var completion = new TurnCompletion(state, ref, permit, link, false);
            state.owners.put(ref, new GatewayConnection.Owner(state.ctx, permit, completion, ops));
            prepared = ops.prepareTravel(travel, () -> state.travelReady.put("travel", permit));

            // Delegate to the real queue and count every timeout created for this operation only.
            observer = new ScheduledThreadPoolExecutor(1) {
                @Override public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
                    var handle = timer.schedule(task, delay, unit);
                    if (task instanceof GatewayStreamEndpoint.TravelTimeout timeout && timeout.operations() == ops)
                        alarms.add(handle);
                    return handle;
                }
                @Override public <V> ScheduledFuture<V> schedule(Callable<V> task, long delay, TimeUnit unit) {
                    return timer.schedule(task, delay, unit);
                }
                @Override public boolean remove(Runnable job) { return timer.remove(job); }
            };
            ReflectionTestUtils.setField(gateway.streamEndpoint(), "scheduler", observer);
        }

        public boolean prepared() { return prepared; }
        public ScheduledThreadPoolExecutor timer() { return timer; }
        public List<ScheduledFuture<?>> alarms() { return alarms; }

        @Override public void close() {
            ReflectionTestUtils.setField(gateway.streamEndpoint(), "scheduler", timer);
            observer.shutdownNow();
        }
    }
}
