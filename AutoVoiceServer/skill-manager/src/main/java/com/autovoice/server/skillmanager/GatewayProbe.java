package com.autovoice.server.skillmanager;

import com.fasterxml.jackson.databind.JsonNode;
import okhttp3.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import static com.autovoice.server.skillmanager.StudioRunner.*;
import static com.autovoice.server.skillmanager.StudioStore.*;

/** Dedicated client session, no Android executor, no selection or dispatch acknowledgements. */
final class GatewayProbe {
    private final OkHttpClient http=new OkHttpClient.Builder().followRedirects(false).build();
    static final List<String> INPUTS=List.of("导航到上海虹桥机场T2航站楼","导航到三亚凤凰国际机场","找北京的星巴克","找北京南站附近的充电站");
    private final String url;
    GatewayProbe(String url){this.url=url;}
    Result test(String input,String token){
        String id=UUID.randomUUID().toString();
        var future=new CompletableFuture<JsonNode>();
        var sent=new AtomicLong();
        var events=new CopyOnWriteArrayList<Event>();
        events.add(new Event("网关文本 · utteranceId",0,id));
        long start=System.nanoTime();
        var socket=http.newWebSocket(new Request.Builder().url(url).build(),new WebSocketListener(){
            void send(WebSocket ws,String type,Object payload){
                ws.send(JSON.valueToTree(Map.of("type",type,"payload",payload)).toString());
            }
            @Override public void onOpen(WebSocket ws,Response response){
                send(ws,"hello",Map.of("client","autovoice-android","protocolVersion","1.2","capabilities",
                        List.of("navigation_route_preview"),"deviceId","demo-1","authToken",token));
            }
            @Override public void onMessage(WebSocket ws,String data){
                try{
                    var msg=JSON.readTree(data);
                    var p=msg.path("payload");
                    var type=msg.path("type").asText();
                    if(type.equals("ready") && sent.compareAndSet(0,System.nanoTime())){
                        send(ws,"text_request",Map.of("sessionId",p.path("sessionId").asText(),"requestId",id,
                                "utteranceId",id,"segmentId",id,"text",input,"language",p.path("language").asText("zh-CN"),
                                "inputSource","text","contextVersion",1,"context",Map.of()));
                    }else if(type.equals("error")) future.completeExceptionally(new IllegalStateException());
                    else if(sent.get()!=0 && List.of("requestId","utteranceId","segmentId").stream().anyMatch(k->id.equals(p.path(k).asText()))){
                        if(type.equals("reply")) future.complete(p);
                        else if(type.equals("pending") && events.size()<5)
                            events.add(new Event("等待通知 · 非候选",0,elapsed(sent.get())));
                    }
                }catch(Exception e){future.completeExceptionally(e);}
            }
            @Override public void onFailure(WebSocket ws,Throwable error,Response response){future.completeExceptionally(error);}
            @Override public void onClosed(WebSocket ws,int code,String reason){future.completeExceptionally(new IllegalStateException());}
        });
        try{
            var p=future.get(60,TimeUnit.SECONDS);
            long ms=elapsed(sent.get());
            var intent=p.path("intent");
            var items=intent.at("/slots/candidates/value");
            if(items.isTextual()) items=JSON.readTree(items.asText());
            boolean candidates=items!=null && items.isArray() && !items.isEmpty() && "choose_destination".equals(intent.path("intent").asText());
            events.add(new Event(candidates?"候选返回":"最终回复",0,StudioEvidence.copy(intent)));
            String reply=StudioEvidence.mask(p.path("text").asText(p.path("speakText").asText("")));
            boolean nav=INPUTS.contains(input);
            return new Result(events,reply,nav&&!candidates?"失败":"待复核",
                    List.of(nav&&!candidates?"未返回候选":"请核对真实业务结果，网关未提供完整工具断言"),ms,
                    List.of(new Timing("gateway",0,candidates?"候选返回":"最终回复","ok",ms)));
        } catch(Exception e){
            if(e instanceof InterruptedException)Thread.currentThread().interrupt();
            return new Result(events,"","运行异常",List.of("网关连接、鉴权或响应失败"),elapsed(sent.get()==0?start:sent.get()),List.of());
        } finally {socket.close(1000,"done");}
    }
    private static long elapsed(long start){return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);}
}
