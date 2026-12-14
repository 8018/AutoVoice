package com.autovoice.server.navigation;

import com.autovoice.server.contracts.*;
import com.fasterxml.jackson.databind.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.*;

/** Singleton navigation policy. The injected reader is the verified navigation resolver, never a model reply. */
public final class NavigationBusinessPolicy implements BusinessDomainPolicy {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final BiFunction<SessionContext,String,CompletableFuture<Reply>> verifiedSearch;
    private final NavigationAttributeDialogue attributes;
    private final NavigationChargingDialogue charging;
    public NavigationBusinessPolicy(Function<String,CompletableFuture<Reply>> verifiedSearch){this(verifiedSearch,NavigationAttributeSource.UNAVAILABLE,java.time.Clock.systemUTC());}
    public NavigationBusinessPolicy(Function<String,CompletableFuture<Reply>> verifiedSearch,NavigationAttributeSource source,java.time.Clock clock){
        this(verifiedSearch,source,NavigationChargingSource.UNAVAILABLE,clock);
    }
    public NavigationBusinessPolicy(Function<String,CompletableFuture<Reply>> verifiedSearch,NavigationAttributeSource attributes,
                                    NavigationChargingSource charging,java.time.Clock clock){
        this((context,arguments)->verifiedSearch.apply(arguments),attributes,charging,clock);
    }
    public NavigationBusinessPolicy(BiFunction<SessionContext,String,CompletableFuture<Reply>> verifiedSearch,NavigationAttributeSource attributes,
                                    NavigationChargingSource charging,java.time.Clock clock){
        this.verifiedSearch=Objects.requireNonNull(verifiedSearch);this.attributes=new NavigationAttributeDialogue(attributes,clock);
        this.charging=new NavigationChargingDialogue(charging,clock);
    }
    public String domain(){return "navigation";}
    public boolean accepts(String transcript) {
        if(transcript==null)return false;if(charging.accepts(transcript)||attributes.accepts(transcript))return true;String text=compact(transcript);
        return !legacy(text) && text.matches("^(?:请|帮我|麻烦)?(?:导航(?:到|去)?|开始导航|打开导航|带我去|我要去|我想去|去).*$");
    }
    public CompletableFuture<Optional<Decision>> prepare(Input input,BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback) {
        String text=compact(input.transcript());
        if(input.slots().containsKey("charging.request")) {
            if(text.matches("^(?:取消(?:导航|行程|补能(?:规划)?)?|算了|不去了|关闭导航)$"))
                return ready(input.slots(),new DialogueProposal.Result("已取消补能请求",DialogueProposal.Completion.NONE));
            return charging.prepare(input);
        }
        if(input.slots().containsKey("attribute.query")) {
            if(text.matches("^(?:取消(?:导航|请求)?|算了|不去了|关闭导航)$"))
                return ready(input.slots(),new DialogueProposal.Result("已取消地点条件请求",DialogueProposal.Completion.NONE));
            return attributes.prepare(input);
        }
        if(charging.accepts(input.transcript()))return charging.prepare(input);
        if(attributes.accepts(input.transcript()))return attributes.prepare(input);
        if(legacy(text))return CompletableFuture.completedFuture(Optional.empty());
        if(text.matches("^(?:取消(?:导航)?|算了|不去了|关闭导航)$"))return ready(input.slots(),new DialogueProposal.Result("已取消导航请求",DialogueProposal.Completion.NONE));
        String destination=text.replaceFirst("^(?:请|帮我|麻烦)?(?:开始导航|打开导航|导航(?:到|去)?|带我去|我要去|我想去|改(?:去|到|成)|换(?:去|到)|去)","");
        if(destination.isBlank())return ready(Map.of(),new DialogueProposal.AskInfo("你想去哪里？","destination",DialogueProposal.AnswerType.PLACE,DialogueProposal.Completion.RETURN_TO_CLOUD));
        if(destination.length()>256 || destination.matches("^(?:第?[一二两三四五六七八九0-9]+个?|不知道|随便|嗯|好的)$"))return ready(input.slots(),new DialogueProposal.Error("请说具体地点，或选择列表中的候选","DESTINATION_REQUIRED",DialogueProposal.Completion.NONE));
        if(input.expectation()==null && !accepts(input.transcript()))return CompletableFuture.completedFuture(Optional.empty());
        var request=JSON.createObjectNode();request.putArray("destinations").add(destination);
        String location=RequestLocation.nearbyLocation(input.context());if(location!=null)request.put("location",location);
        var reference=RequestLocation.from(input.context());if(reference!=null && reference.referenceCity(System.currentTimeMillis())!=null)request.put("locationReferenceCity",reference.referenceCity(System.currentTimeMillis()));
        CompletableFuture<Reply> source;
        try {source=verifiedSearch.apply(input.context(),request.toString());}catch(RuntimeException failure){source=CompletableFuture.failedFuture(failure);}
        var pending=source;
        var output=new CompletableFuture<Optional<Decision>>() {
            @Override public boolean cancel(boolean interrupt){boolean changed=super.cancel(interrupt);if(changed)pending.cancel(interrupt);return changed;}
        };
        source.whenComplete((reply,error)->{
            if(output.isDone())return;
            if(error!=null){output.complete(Optional.of(error(destination,"SEARCH_FAILED","地点查询暂时失败，请稍后重试")));return;}
            try {
                Intent intent=reply==null?null:reply.intent();
                if(intent==null||!"navigation".equals(intent.domain())||!"choose_destination".equals(intent.intent())||intent.slots().containsKey("routePreviewPreference")) {
                    output.complete(Optional.of(error(destination,"NO_RESULTS",reply!=null&&reply.text()!=null?reply.text():"未找到可靠地点，请补充地点名称")));return;
                }
                var raw=intent.slots().get("candidates");if(raw==null||!(raw.value() instanceof String encoded))throw new IllegalArgumentException("missing candidates");
                JsonNode nodes=JSON.readTree(encoded);if(!nodes.isArray()||nodes.isEmpty()||nodes.size()>20)throw new IllegalArgumentException("invalid candidate list");
                var candidates=new ArrayList<DialogueProposal.Candidate>();
                for(JsonNode node:nodes) {
                    if(node.path("readOnly").asBoolean(false)||node.path("synthetic").asBoolean(false)||node.has("attributeVerification"))
                        throw new IllegalArgumentException("attribute evidence requires selection-time revalidation");
                    if(!node.path("poiname").isTextual()||!node.path("lat").isNumber()||!node.path("lon").isNumber())throw new IllegalArgumentException("invalid coordinates");
                    // Legacy NavigationToolFacade uses Amap coordinates; explicit systems are preserved.
                    String system=node.has("coordinateSystem")?node.get("coordinateSystem").textValue():"GCJ02";
                    var target=new DialogueProposal.Destination(node.get("poiname").textValue(),node.get("lat").doubleValue(),node.get("lon").doubleValue(),DialogueProposal.CoordinateSystem.valueOf(system));
                    candidates.add(new DialogueProposal.Candidate(UUID.randomUUID().toString(),target.label(),new DialogueProposal.Command(UUID.randomUUID().toString(),"NAVIGATE",target)));
                }
                if (NavigationCandidateReplies.direct(intent, candidates.size())) {
                    var only = candidates.getFirst();
                    output.complete(Optional.of(new Decision(Map.of("destination",destination),
                            new DialogueProposal.Execute("正在为你导航到" + only.label(), only.command(),
                                    DialogueProposal.Completion.LOCAL_EXECUTE))));
                    return;
                }
                String prompt="请选择目的地：";for(int i=0;i<candidates.size();i++)prompt+="第"+(i+1)+"个，"+candidates.get(i).label()+"；";
                output.complete(Optional.of(new Decision(Map.of("destination",destination),new DialogueProposal.Select(prompt,UUID.randomUUID().toString(),candidates,DialogueProposal.Completion.LOCAL_EXECUTE))));
            } catch(RuntimeException|java.io.IOException invalid) {output.complete(Optional.of(error(destination,"INVALID_RESULTS","地点结果无效，请重新搜索")));}
        });
        return output;
    }
    @Override public CompletableFuture<Optional<Decision>> event(Input input,DialogueEvent event){
        return input.slots().containsKey("charging.request")?charging.event(input,event):attributes.event(input,event);
    }
    private static Decision error(String destination,String code,String prompt){return new Decision(Map.of("destination",destination),new DialogueProposal.Error(prompt,code,DialogueProposal.Completion.NONE));}
    private static CompletableFuture<Optional<Decision>> ready(Map<String,String> slots,DialogueProposal.Directive directive){return CompletableFuture.completedFuture(Optional.of(new Decision(slots,directive)));}
    private static String compact(String value){return value==null?"":value.replaceAll("[\\s，。！？,.!?]","");}
    private static boolean legacy(String text){return text.matches(".*(?:然后|再去|途经|顺路|高速|收费|红绿灯|路线|路程|多久|多远|几点|剩余|回家|公司|附近|最近|充电|停车|营业|开放|评分|公里|加油|换一批|实时|出口|入口|无障碍|取号|排队|接人|买杯|吃饭|喝咖啡|办事|买东西).*");}
}
