package com.autovoice.server.gateway;

import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.dialogue.Reply;
import org.springframework.web.socket.*;
import java.util.*;
import java.util.concurrent.*;
import java.lang.reflect.Proxy;
import java.io.IOException;

public final class EndpointProbe {
    public static void main(String[] args) throws Exception {
        for (String mode : List.of("control", "full", "failure")) run(args[2], mode);
        System.out.println("PASS");
    }

    static void run(String endpoint, String mode) throws Exception {
        var link = new GatewayDownlink(s -> true);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var failed = new CountDownLatch(1);
        var delivered = new LinkedBlockingQueue<String>();
        var receipts = new LinkedBlockingQueue<OutboundFrame.Result>();
        var socket = (WebSocketSession) Proxy.newProxyInstance(EndpointProbe.class.getClassLoader(),
                new Class[]{WebSocketSession.class}, (self, method, args) -> switch (method.getName()) {
            case "hashCode" -> System.identityHashCode(self);
            case "equals" -> self == args[0];
            case "isOpen" -> true;
            case "sendMessage" -> {
                if (args[0] instanceof BinaryMessage || ((TextMessage)args[0]).getPayload().contains("audio_reply_start")) {
                    delivered.add("prefix");
                    yield null;
                }
                entered.countDown();
                if (!resume.await(5, TimeUnit.SECONDS)) throw new IOException("barrier");
                if (mode.equals("failure")) throw new IOException("injected");
                delivered.add(((TextMessage)args[0]).getPayload());
                yield null;
            }
            default -> throw new UnsupportedOperationException(method.getName());
        });
        var h = link.register(socket, 1, handle -> {
            link.release(handle);
            failed.countDown();
        });
        var ref = new TurnRef(1, "u", "s", "r", 1);
        var out = link.bind(h, ref, () -> OutboundFrame.Claim.SEND, receipts::add, false);
        var ctx = new SessionContext("local", "zh", Map.of(
                NavigationTurns.CONNECTION, new NavigationTurns.Connection("local","1",null),
                NavigationTurns.INPUT, new NavigationTurns.Input("u",null,null)));
        try {
            boolean full = mode.equals("full");
            if (endpoint.equals("tail")) {
                out.send(socket,"audio_reply_start",Map.of("segmentId","s"));
                out.sendBinary(socket,new byte[]{1,2});
                for (int i=0;i<2;i++) {
                    if (receipts.poll(5,TimeUnit.SECONDS)!=OutboundFrame.Result.WRITTEN
                            || !"prefix".equals(delivered.poll())) throw new AssertionError("stream prefix");
                }
            }
            if (full) {
                out.send(socket,"pending",Map.of());
                if (!entered.await(5,TimeUnit.SECONDS)) throw new AssertionError("no active write");
                for (int i=1; i<256; i++) out.send(socket,"decision",Map.of());
                if (h.writer.snapshot().frames()!=256) throw new AssertionError("not full");
            } else resume.countDown();
            switch (endpoint) {
                case "terminal" -> out.sendTerminal(socket, ref, TurnCompletion.Outcome.CANCELLED);
                case "tts" -> {
                    if (out.sendTts(h, ctx, "s", Map.of("segmentId","s")) == full)
                        throw new AssertionError("tts admission");
                }
                case "navigation" -> out.sendNavigation(socket, ctx, new Reply.NavigationProposal(
                        "u",null,"RESOLVED","NAVIGATE",List.of(),List.of(),"q",List.of(Map.of("stopId","stop-1","missing","museum"))),"s","r",false);
                case "ack" -> out.send(socket,"dialogue_event_result",Map.of("inReplyToEventId","e","businessTaskId","t","status","ACCEPTED"));
                case "tail" -> out.send(socket,"audio_reply_end",Map.of("segmentId","s"));
                default -> throw new AssertionError(endpoint);
            }
            resume.countDown();
            if (mode.equals("control")) {
                if (delivered.poll(5,TimeUnit.SECONDS)==null) throw new AssertionError("missing output");
                if (!endpoint.equals("tts") && receipts.poll(5,TimeUnit.SECONDS)!=OutboundFrame.Result.WRITTEN)
                    throw new AssertionError("missing receipt");
            } else if (!failed.await(5,TimeUnit.SECONDS) || link.current(h)
                    || h.writer.snapshot().cause()!=(full ? ConnectionWriter.Cause.FULL : ConnectionWriter.Cause.FAILURE))
                throw new AssertionError("silent success");
            if (!ProbeBarrier.await() || delivered.size() > (full ? 1 : 0)
                    || (full && delivered.stream().anyMatch(s -> !s.contains("pending"))))
                throw new AssertionError("unexpected delivery");
            System.out.println("OBS "+endpoint+" "+mode+" cause="+h.writer.snapshot().cause());
        } finally {
            resume.countDown();
            link.release(h);
        }
    }

    static class ProbeBarrier {
        static boolean await() throws InterruptedException {
            long until = System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while (!review.Probe.complete() && System.nanoTime()<until) Thread.sleep(1);
            return review.Probe.complete();
        }
    }
}
