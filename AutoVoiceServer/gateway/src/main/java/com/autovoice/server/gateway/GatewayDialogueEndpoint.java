package com.autovoice.server.gateway;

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
        var output = downlink.guarded(downlink.handle(socket), event, current);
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
                if(error!=null || value==null || value.receipt()==null
                        || GatewayNavigationGuards.retired(value.proposal())
                        || !event.eventId().equals(value.receipt().inReplyToEventId())
                        || !event.businessTaskId().equals(value.receipt().businessTaskId())) {
                    sendReceipt(output,socket,context,failure(event,DialogueEventResult.Status.INVALID_REQUEST));return;
                }
                if(!current.getAsBoolean())return;
                if(value.proposal()!=null && !dialogue.stage(context,value.proposal())) {
                    if(!current.getAsBoolean())return;
                    sendReceipt(output,socket,context,failure(event,DialogueEventResult.Status.STALE_REVISION));return;
                }
                if(!current.getAsBoolean())return;
                sendReceipt(output,socket,context,value.receipt());
                if(value.proposal()!=null && current.getAsBoolean()) {
                    Map<String,Object> payload = new java.util.LinkedHashMap<>(Map.of("kind","dialogue","dialogue",value.proposal(),"inReplyToEventId",event.eventId()));
                    sendEventFrame(output,socket,context,"reply",payload);
                }
            }
        }));
        try {
            (priority?controls:workers).execute(()->{
                if(response.isDone() || !current.getAsBoolean()){response.completeExceptionally(new CancellationException());return;}
                try {
                    var future=dialogue.event(context,event);
                    if(future==null)throw new IllegalStateException("missing event future");
                    future.whenComplete((value,error)->{if(error!=null)response.completeExceptionally(error);else response.complete(value);});
                } catch(RuntimeException error){response.completeExceptionally(error);}
            });
        } catch(RejectedExecutionException full){response.complete(new BusinessDialogue.EventResponse(failure(event,DialogueEventResult.Status.BUSY),null));}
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
