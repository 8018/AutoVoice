package com.autovoice.server.navigation;

import com.autovoice.server.contracts.*;
import com.autovoice.server.navigation.ChargingPlanningKernel.*;
import com.autovoice.server.navigation.NavigationChargingSource.Prepared;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** Explicit offers and selection-time revalidation. The existing facade remains read-only. */
final class NavigationChargingDialogue {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String QUERY="charging.request",OWNER="charging.owner",SESSION="charging.session",UNTIL="charging.until";
    private final NavigationChargingSource source;private final Clock clock;
    NavigationChargingDialogue(NavigationChargingSource source,Clock clock){this.source=Objects.requireNonNull(source);this.clock=Objects.requireNonNull(clock);}
    boolean accepts(String text){try{return source.supports(text);}catch(RuntimeException unavailable){return true;}}
    CompletableFuture<Optional<BusinessDomainPolicy.Decision>> prepare(BusinessDomainPolicy.Input input){
        if(!authorized(input.context()))return ready(error("当前设备会话不支持受限补能行程，请更新应用后重新确认","CHARGING_SESSION_REQUIRED"));
        try {
            if(input.slots().containsKey(QUERY)) {
                if(!Objects.equals(input.context().owner(),input.slots().get(OWNER))||!Objects.equals(input.context().sessionId(),input.slots().get(SESSION)))
                    return ready(error("补能条件所属会话已变化，请重新规划","CHARGING_SESSION_CHANGED"));
                var previous=JSON.readValue(input.slots().get(QUERY),Request.class);
                return read(source.revise(input.context(),previous,input.transcript()),p->offer(input,p),
                    result->retainOnFailure(input,input.slots().getOrDefault("charging.summary","原补能条件"),result));
            }
            if(!source.supports(input.transcript()))return ready(error("补能来源已变化，请重新说明需求","CHARGING_UNAVAILABLE"));
            return read(source.prepare(input.context(),input.transcript()),p->offer(input,p));
        } catch(RuntimeException|java.io.IOException unavailable){
            var failure=error("补能数据暂不可用，未提交导航","CHARGING_UNAVAILABLE");
            return ready(input.slots().containsKey(QUERY)?retainOnFailure(input,input.slots().getOrDefault("charging.summary","原补能条件"),failure):failure);
        }
    }
    CompletableFuture<Optional<BusinessDomainPolicy.Decision>> event(BusinessDomainPolicy.Input input,DialogueEvent event){
        if(!input.slots().containsKey(QUERY))return CompletableFuture.completedFuture(Optional.empty());
        if(!authorized(input.context())||!Objects.equals(input.context().owner(),input.slots().get(OWNER))||
            !Objects.equals(input.context().sessionId(),input.slots().get(SESSION))||!input.context().sessionId().equals(event.sessionId()))
            return ready(error("补能确认会话已变化，请重新规划","CHARGING_SESSION_CHANGED"));
        if(event.event()!=DialogueEvent.Type.SELECT||!(input.expectation() instanceof DialogueProposal.Select selection)||
            selection.completion()!=DialogueProposal.Completion.RETURN_TO_CLOUD||!selection.candidateSetId().equals(event.candidateSetId()))
            return CompletableFuture.completedFuture(Optional.empty());
        var chosen=selection.candidates().stream().filter(c->c.candidateId().equals(event.candidateId())).findFirst().orElse(null);
        String option=input.slots().get("charging.option."+event.candidateId());
        String proof=input.slots().get("charging.proof."+event.candidateId());
        if(chosen==null||chosen.command()==null||option==null||proof==null)return CompletableFuture.completedFuture(Optional.empty());
        try {
            Request request=JSON.readValue(input.slots().get(QUERY),Request.class);long deadline=Long.parseLong(input.slots().get(UNTIL));
            if(clock.millis()>=deadline)return ready(retainOnFailure(input,chosen.label(),error("补能方案证据已过期，请重新规划确认","CHARGING_EXPIRED")));
            return read(source.current(input.context(),request),p->{
                if(clock.millis()>=deadline)return error("补能方案证据已过期，请重新规划确认","CHARGING_EXPIRED");
                if(p==null||!request.equals(p.request()))return error("补能条件已变化，请重新确认","CHARGING_CHANGED");
                var current=verified(p).stream().filter(d->d.optionId().equals(option)).findFirst().orElse(null);
                if(current==null||!proof.equals(proof(current,p.snapshot()))||!command(current,chosen.command().commandId()).equals(chosen.command()))
                    return error("车辆、路线、站点或补能计划已变化，不能沿用原确认，请重新规划","CHARGING_CHANGED");
                long until=Math.min(deadline,current.validUntil().toEpochMilli());
                if(clock.millis()>=until)return error("补能证据已过期，请重新确认","CHARGING_EXPIRED");
                return new BusinessDomainPolicy.Decision(input.slots(),new DialogueProposal.Execute(
                    "已重新核验所选补能方案，提交完整行程；预计电量仍依赖计划假设",chosen.command(),DialogueProposal.Completion.LOCAL_EXECUTE),until);
            },result->retainOnFailure(input,chosen.label(),result));
        } catch(RuntimeException|java.io.IOException invalid){return ready(retainOnFailure(input,chosen.label(),error("补能确认信息无效，请重新规划","CHARGING_UNAVAILABLE")));}
    }
    private BusinessDomainPolicy.Decision offer(BusinessDomainPolicy.Input input,Prepared prepared){
        var drafts=verified(prepared).stream().limit(3).toList();
        if(drafts.isEmpty())return error("没有方案通过车辆、站点及电量条件核验，未提交导航","CHARGING_UNVERIFIED");
        var slots=new HashMap<String,String>();
        try{slots.put(QUERY,JSON.writeValueAsString(prepared.request()));}catch(java.io.IOException invalid){return error("补能条件无效","CHARGING_INVALID");}
        slots.put(OWNER,input.context().owner());slots.put(SESSION,input.context().sessionId());
        long until=drafts.stream().mapToLong(d->d.validUntil().toEpochMilli()).min().orElseThrow();slots.put(UNTIL,Long.toString(until));
        var candidates=new ArrayList<DialogueProposal.Candidate>();
        var prompt=new StringBuilder("请选择完整补能方案，选择后将重核。预计电量依赖分段能耗及按计划补入电量的假设，不保证实际可达；未估算充电时长。 ");
        for(var d:drafts){
            String id=UUID.randomUUID().toString();String label=label(d);
            candidates.add(new DialogueProposal.Candidate(id,label,command(d,UUID.randomUUID().toString())));
            slots.put("charging.option."+id,d.optionId());slots.put("charging.proof."+id,proof(d,prepared.snapshot()));
            prompt.append("第").append(candidates.size()).append("个，").append(label).append("；");
        }
        slots.put("charging.summary",candidates.getFirst().label());
        return new BusinessDomainPolicy.Decision(slots,new DialogueProposal.Select(prompt.toString(),UUID.randomUUID().toString(),candidates,DialogueProposal.Completion.RETURN_TO_CLOUD),until);
    }
    private List<Draft> verified(Prepared p){
        if(p==null||p.request()==null||p.snapshot()==null)return List.of();
        return ChargingPlanningKernel.plan(p.request(),p.snapshot(),clock.instant()).drafts().stream()
            .filter(d->!d.synthetic()&&d.validUntil()!=null&&clock.millis()<d.validUntil().toEpochMilli())
            .filter(d->d.stops().stream().allMatch(s->s.type()==StopType.REST||s.availability()==Availability.AVAILABLE)).toList();
    }
    private static boolean authorized(SessionContext c){return !c.owner().isBlank()&&Boolean.TRUE.equals(c.attrs().get(BusinessDialogue.ORDERED_TRIP_CAPABILITY));}
    private static DialogueProposal.Destination destination(Place p){return new DialogueProposal.Destination(p.label(),p.latitude(),p.longitude(),DialogueProposal.CoordinateSystem.valueOf(p.coordinateSystem()));}
    private static DialogueProposal.Command command(Draft d,String id){return new DialogueProposal.Command(id,d.stops().isEmpty()?"NAVIGATE":"NAVIGATE_TRIP",destination(d.destination()),d.stops().stream().map(s->destination(s.place())).toList());}
    private static String proof(Draft d,Snapshot s){
        try {
            // Fresh timestamps may change. The confirmed places, quantities, energy assumptions,
            // vehicle/route identity and remaining route may not change under the same confirmation.
            byte[] bytes=JSON.writeValueAsBytes(List.of(d.destination(),d.stops(),d.energy(),d.vehicleVersion(),d.routeVersion(),s.remainingRoute().value()));
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch(java.io.IOException|java.security.NoSuchAlgorithmException invalid){throw new IllegalArgumentException("invalid charging proof",invalid);}
    }
    private static String label(Draft d){
        var parts=new ArrayList<String>();
        for(var step:d.stops()) {
            String value=step.place().label();
            if(step.type()!=StopType.REST)value+=step.chargeWh()==null?"（兼容且当前可用）":"（计划补入"+step.chargeWh().movePointLeft(3).stripTrailingZeros().toPlainString()+"kWh）";
            if(step.restMinutes()!=null)value+="（休息"+step.restMinutes()+"分钟）";parts.add(value);
        }
        parts.add(d.destination().label());String result=String.join("→",parts);
        if(d.arrivalSocPercent()!=null)result+="，预计到达电量"+d.arrivalSocPercent().toPlainString()+"%";
        if(d.energy().initialSocPercent()!=null)result+="（初始电量"+d.energy().initialSocPercent().toPlainString()+"%）";
        return result;
    }
    private static BusinessDomainPolicy.Decision error(String prompt,String code){return new BusinessDomainPolicy.Decision(Map.of(),new DialogueProposal.Error(prompt,code,DialogueProposal.Completion.NONE));}
    private static BusinessDomainPolicy.Decision retainOnFailure(BusinessDomainPolicy.Input input,String label,BusinessDomainPolicy.Decision result){
        if(!(result.directive() instanceof DialogueProposal.Error failure))return result;
        var slots=new HashMap<>(input.slots());
        slots.keySet().removeIf(k->k.startsWith("charging.option.")||k.startsWith("charging.proof."));
        slots.put("charging.summary",label);
        return new BusinessDomainPolicy.Decision(slots,new DialogueProposal.AskInfo(
            failure.prompt()+"。原方案仅供修改，不能执行："+label+"。请说明要调整的条件，或取消本次请求。",
            "charging_conditions",DialogueProposal.AnswerType.TEXT,DialogueProposal.Completion.RETURN_TO_CLOUD));
    }
    private static CompletableFuture<Optional<BusinessDomainPolicy.Decision>> ready(BusinessDomainPolicy.Decision d){return CompletableFuture.completedFuture(Optional.of(d));}
    private CompletableFuture<Optional<BusinessDomainPolicy.Decision>> read(CompletableFuture<Prepared> pending,Function<Prepared,BusinessDomainPolicy.Decision> convert){
        return read(pending,convert,Function.identity());
    }
    private CompletableFuture<Optional<BusinessDomainPolicy.Decision>> read(CompletableFuture<Prepared> pending,Function<Prepared,BusinessDomainPolicy.Decision> convert,
                                                                          Function<BusinessDomainPolicy.Decision,BusinessDomainPolicy.Decision> finish){
        Objects.requireNonNull(pending);
        var output=new CompletableFuture<Optional<BusinessDomainPolicy.Decision>>(){@Override public boolean cancel(boolean interrupt){boolean changed=super.cancel(interrupt);if(changed)pending.cancel(interrupt);return changed;}};
        pending.whenComplete((p,failure)->{
            if(output.isDone())return;BusinessDomainPolicy.Decision result;
            try{result=failure==null?convert.apply(p):error("补能数据读取失败，未提交导航","CHARGING_UNAVAILABLE");}
            catch(RuntimeException invalid){result=error("补能证据无法核验，未提交导航","CHARGING_INVALID");}
            try {output.complete(Optional.of(finish.apply(result)));}
            catch(RuntimeException invalid){output.complete(Optional.of(error("补能确认状态无效，请重新规划","CHARGING_INVALID")));}
        });return output;
    }
}
