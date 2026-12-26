package com.autovoice.server.gateway;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;

import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEvent;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEventResult;
import com.autovoice.server.contracts.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.web.socket.WebSocketSession;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** Control work has separate bounded capacity; never queues behind speech processing. */
final class GatewayDialogueEndpoint implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    // The business runtime memoizes one future per accepted event. A retry may read
    // its receipt, but cannot acquire fresh permission to stage the same proposal.
    private record Submission(long epoch, DialogueEvent event) {}
    private final Map<CompletableFuture<BusinessDialogue.EventResponse>, Submission> submissions =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private final BusinessDialogue dialogue;
    private final GatewayDownlink downlink;
    private final ScheduledExecutorService timer;
    private final long timeoutMs;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(64), r -> { var t=new Thread(r,"gateway-dialogue");t.setDaemon(true);return t; },new ThreadPoolExecutor.AbortPolicy());
    private final ThreadPoolExecutor controls = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(32), r -> { var t=new Thread(r,"gateway-dialogue-control");t.setDaemon(true);return t; },new ThreadPoolExecutor.AbortPolicy());
    GatewayDialogueEndpoint(BusinessDialogue dialogue, GatewayDownlink downlink, ScheduledExecutorService timer) {
        this(dialogue,downlink,timer,5000);
    }
    GatewayDialogueEndpoint(BusinessDialogue dialogue, GatewayDownlink downlink, ScheduledExecutorService timer,long timeoutMs) {
        this.dialogue=dialogue;this.downlink=downlink;this.timer=timer;this.timeoutMs=timeoutMs;
    }
    void request(WebSocketSession socket,SessionContext context,DialogueEvent event,AtomicInteger pending,
                 Object outputLock,BooleanSupplier current) {
        request(socket, context, event, pending, outputLock, current, () -> true, () -> {}, () -> true);
    }

    void request(WebSocketSession socket, SessionContext context, DialogueEvent event, AtomicInteger pending,
                 Object outputLock, BooleanSupplier current, BooleanSupplier latest, Runnable onClosed, BooleanSupplier charge) {
        var writer = downlink.handle(socket);
        var output = downlink.guarded(writer, event, current);
        BooleanSupplier canPropose = () -> current.getAsBoolean() && latest.getAsBoolean();
        var proposals = downlink.guarded(writer, event, canPropose);
        boolean priority=event.event()==DialogueEvent.Type.CLOSE || event.event()==DialogueEvent.Type.ADOPT_PROPOSAL;
        if(pending.incrementAndGet()>(priority?18:16)) {
            pending.decrementAndGet();
            synchronized(outputLock){if(current.getAsBoolean())sendReceipt(output,socket,context,failure(event,DialogueEventResult.Status.BUSY));}
            return;
        }
        var response=new CompletableFuture<BusinessDialogue.EventResponse>();
        var timeout=timer.schedule(()->Thread.startVirtualThread(()->response.complete(new BusinessDialogue.EventResponse(failure(event,DialogueEventResult.Status.BUSY),null))),timeoutMs,TimeUnit.MILLISECONDS);
        downlink.drain.observe(response.whenComplete((value,error)->{
            timeout.cancel(false);pending.decrementAndGet();
            synchronized(outputLock) {
                if(!current.getAsBoolean())return;
                if (error != null || value == null || !matches(event, value.receipt())) {
                    sendReceipt(output, socket, context, failure(event, DialogueEventResult.Status.INVALID_REQUEST));
                    return;
                }
                // A committed event is independent of whether its directive may still be shown.
                sendReceipt(output, socket, context, value.receipt());
                var proposal = value.proposal();
                if (proposal != null && value.receipt().status() == DialogueEventResult.Status.ACCEPTED
                        && event.businessTaskId().equals(proposal.businessTaskId())
                        && event.baseRevision() == proposal.baseRevision()
                        && proposal.proposalId().equals(value.receipt().proposalId())
                        && !GatewayNavigationGuards.retired(proposal)
                        && canPropose.getAsBoolean() && dialogue.stage(context, proposal)
                        && canPropose.getAsBoolean()) {
                    Map<String,Object> payload = new java.util.LinkedHashMap<>(Map.of("kind","dialogue","dialogue",value.proposal(),"inReplyToEventId",event.eventId()));
                    sendEventFrame(proposals,socket,context,"reply",payload);
                }
            }
        }));
        try {
            (priority?controls:workers).execute(()->{
                if(response.isDone() || !current.getAsBoolean()){response.completeExceptionally(new CancellationException());return;}
                try {
                    if (event.event() != DialogueEvent.Type.CLOSE && !latest.getAsBoolean()) {
                        response.complete(new BusinessDialogue.EventResponse(
                                failure(event, DialogueEventResult.Status.STALE_REVISION), null));
                        return;
                    }
                    if (!charge.getAsBoolean()) { response.completeExceptionally(new CancellationException()); return; }
                    var future=dialogue.event(context,event);
                    if(future==null)throw new IllegalStateException("missing event future");
                    var submission = new Submission(writer.epoch, event);
                    var original = submissions.putIfAbsent(future, submission);
                    if (original != null && !original.equals(submission)) {
                        // Includes revision and commandId, which the receipt wire format omits.
                        response.complete(new BusinessDialogue.EventResponse(
                                failure(event, DialogueEventResult.Status.EVENT_CONFLICT), null));
                        return;
                    }
                    future.whenComplete((value, error) -> {
                        if (error != null) response.completeExceptionally(error);
                        else if (original != null && value != null)
                            response.complete(new BusinessDialogue.EventResponse(value.receipt(), null));
                        else {
                            // The store accepts CLOSE exactly once per task. Retries reuse the memoized
                            // future above. A transport timeout cannot undo a committed close.
                            try {
                                if (original == null && event.event() == DialogueEvent.Type.CLOSE
                                        && value != null && matches(event, value.receipt())
                                        && value.receipt().status() == DialogueEventResult.Status.ACCEPTED
                                        && current.getAsBoolean()) onClosed.run();
                            } finally {
                                response.complete(value);
                            }
                        }
                    });
                } catch(RuntimeException error){response.completeExceptionally(error);}
            });
        } catch(RejectedExecutionException full){response.complete(new BusinessDialogue.EventResponse(failure(event,DialogueEventResult.Status.BUSY),null));}
    }
    private static boolean matches(DialogueEvent event, DialogueEventResult receipt) {
        if (receipt == null || !event.eventId().equals(receipt.inReplyToEventId())
                || !event.businessTaskId().equals(receipt.businessTaskId())) return false;
        // Rejections may report a different current revision. CLOSE carries no revision.
        if (receipt.status() != DialogueEventResult.Status.ACCEPTED
                && receipt.status() != DialogueEventResult.Status.DUPLICATE) return true;
        if (event.event() == DialogueEvent.Type.CLOSE) return true;
        if (receipt.committedRevision() == null) return false;
        long revision = receipt.committedRevision();
        return (revision == event.baseRevision() || revision == event.baseRevision() + 1)
                && (event.proposalId() == null || receipt.proposalId() == null
                    || event.proposalId().equals(receipt.proposalId()));
    }

    private static DialogueEventResult failure(DialogueEvent event,DialogueEventResult.Status status){return new DialogueEventResult(event.eventId(),event.businessTaskId(),status,null,null);}
    private void sendReceipt(GatewayDownlink output, WebSocketSession socket, SessionContext context, DialogueEventResult receipt) {
        sendEventFrame(output,socket, context, "dialogue_event_result", JSON.convertValue(receipt,new TypeReference<Map<String,Object>>(){}));
    }
    private void sendEventFrame(GatewayDownlink output, WebSocketSession socket, SessionContext context, String type, Map<String,Object> payload) {
        if (context.attrs().get("conversationId") instanceof String conversation) payload.put("conversationId",conversation);
        output.send(socket,type,payload);
    }
    public void close(){workers.shutdownNow();controls.shutdownNow();}
}
