package com.autovoice.server.navigation;

import com.autovoice.server.contracts.*;
import com.autovoice.server.navigation.NavigationAttributeVerifier.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** Conditional navigation decisions backed by the production verifier, never ordinary search text. */
final class NavigationAttributeDialogue {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String MARKER="attribute.query", OWNER="attribute.owner", SESSION="attribute.session", UNTIL="attribute.until";
    private final NavigationAttributeSource source;
    private final Clock clock;
    NavigationAttributeDialogue(NavigationAttributeSource source,Clock clock){this.source=Objects.requireNonNull(source);this.clock=Objects.requireNonNull(clock);}
    boolean accepts(String text){
        try {return source.supports(text);}
        catch(RuntimeException unavailable){return true;} // Claim the turn so conditions cannot fall through to ordinary search.
    }
    CompletableFuture<Optional<BusinessDomainPolicy.Decision>> prepare(BusinessDomainPolicy.Input input) {
        if(input.context().owner().isBlank())return ready(error("需要有效的设备会话才能核验地点条件","ATTRIBUTE_SESSION_REQUIRED"));
        try {
            if(input.slots().containsKey(MARKER)) {
                if(!Objects.equals(input.context().owner(),input.slots().get(OWNER))||!Objects.equals(input.context().sessionId(),input.slots().get(SESSION)))
                    return ready(error("地点条件所属会话已变化，请重新搜索","ATTRIBUTE_SESSION_CHANGED"));
                Query original=JSON.readValue(input.slots().get(MARKER),Query.class);
                return read(source.revise(input.context(),original,input.transcript()),snapshot->offer(input,snapshot),result->retainOnFailure(input,result));
            }
            if(!source.supports(input.transcript()))return ready(error("地点条件来源状态已变化，请重新搜索确认","ATTRIBUTE_UNAVAILABLE"));
            return read(source.prepare(input.context(),input.transcript()),snapshot->offer(input,snapshot));
        }
        catch(RuntimeException|java.io.IOException unavailable){
            var failure=error("地点条件来源暂时不可用，请稍后重试","ATTRIBUTE_UNAVAILABLE");
            return ready(input.slots().containsKey(MARKER)?retainOnFailure(input,failure):failure);
        }
    }
    CompletableFuture<Optional<BusinessDomainPolicy.Decision>> event(BusinessDomainPolicy.Input input,DialogueEvent event) {
        if(!input.slots().containsKey(MARKER))return CompletableFuture.completedFuture(Optional.empty());
        if(!Objects.equals(input.context().owner(),input.slots().get(OWNER)) || input.context().owner().isBlank() ||
            !Objects.equals(input.context().sessionId(),input.slots().get(SESSION)) || !input.context().sessionId().equals(event.sessionId()))
            return ready(error("地点核验会话已变化，请重新搜索","ATTRIBUTE_SESSION_CHANGED"));
        if(event.event()!=DialogueEvent.Type.SELECT || !(input.expectation() instanceof DialogueProposal.Select selection) ||
            selection.completion()!=DialogueProposal.Completion.RETURN_TO_CLOUD || !selection.candidateSetId().equals(event.candidateSetId()))
            return CompletableFuture.completedFuture(Optional.empty());
        var chosen=selection.candidates().stream().filter(c->c.candidateId().equals(event.candidateId())).findFirst().orElse(null);
        String poi=input.slots().get("attribute.poi."+event.candidateId());
        if(chosen==null || chosen.command()==null || poi==null)return CompletableFuture.completedFuture(Optional.empty());
        try {
            Query query=JSON.readValue(input.slots().get(MARKER),Query.class);
            long deadline=Long.parseLong(input.slots().get(UNTIL));
            if(clock.millis()>=deadline)return ready(error("地点条件已过期，请重新搜索确认","ATTRIBUTE_EXPIRED"));
            return read(source.current(input.context(),query),snapshot->{
                if(clock.millis()>=deadline)return error("地点条件已过期，请重新搜索确认","ATTRIBUTE_EXPIRED");
                var match=verified(query,snapshot).stream().filter(a->a.place().id().equals(poi)).findFirst().orElse(null);
                if(match==null || !destination(match.place()).equals(chosen.command().destination()))
                    return error("所选地点或条件已变化、无法重新核验；请重新搜索确认","ATTRIBUTE_CHANGED");
                var slots=new HashMap<>(input.slots());slots.put("attribute.version",snapshot.version());
                long until=Math.min(deadline,match.validUntil().toEpochMilli());
                if(clock.millis()>=until)return error("地点条件已过期，请重新搜索确认","ATTRIBUTE_EXPIRED");
                return new BusinessDomainPolicy.Decision(slots,new DialogueProposal.Execute("条件已重新核验，提交所选地点的导航请求",
                    chosen.command(),DialogueProposal.Completion.LOCAL_EXECUTE),until);
            });
        } catch(RuntimeException|java.io.IOException invalid) {return ready(error("地点核验信息不可用，请重新搜索","ATTRIBUTE_UNAVAILABLE"));}
    }
    private BusinessDomainPolicy.Decision offer(BusinessDomainPolicy.Input input,Snapshot snapshot) {
        if(snapshot==null || snapshot.query()==null)return error("暂无可核验的地点属性来源，不能确认这些条件","ATTRIBUTE_UNAVAILABLE");
        Query query=snapshot.query();
        if(query.destination()==null || query.destination().isBlank() || query.destination().length()>256)
            return error("地点条件不完整，请重新说明","ATTRIBUTE_QUERY_INVALID");
        var verified=verified(query,snapshot).stream().limit(3).toList();
        if(verified.isEmpty())return error("没有地点通过全部条件核验，请明确是否调整条件","ATTRIBUTE_UNVERIFIED");
        var slots=new HashMap<String,String>();
        try {slots.put(MARKER,JSON.writeValueAsString(query));}
        catch(java.io.IOException invalid){return error("地点条件不完整，请重新说明","ATTRIBUTE_QUERY_INVALID");}
        slots.put(OWNER,input.context().owner());slots.put(SESSION,input.context().sessionId());slots.put("attribute.version",snapshot.version());
        long until=verified.stream().mapToLong(a->a.validUntil().toEpochMilli()).min().orElseThrow();slots.put(UNTIL,Long.toString(until));
        var candidates=new ArrayList<DialogueProposal.Candidate>();
        StringBuilder prompt=new StringBuilder("请选择符合条件的地点，选择后将重新核验：");
        for(var assessment:verified) {
            Place place=assessment.place();String id=UUID.randomUUID().toString();
            candidates.add(new DialogueProposal.Candidate(id,place.name(),new DialogueProposal.Command(UUID.randomUUID().toString(),"NAVIGATE",destination(place))));
            slots.put("attribute.poi."+id,place.id());prompt.append("第").append(candidates.size()).append("个，").append(place.name()).append("；");
        }
        return new BusinessDomainPolicy.Decision(slots,new DialogueProposal.Select(prompt.toString(),UUID.randomUUID().toString(),candidates,DialogueProposal.Completion.RETURN_TO_CLOUD),until);
    }
    private List<Assessment> verified(Query query,Snapshot snapshot) {
        return NavigationAttributeVerifier.assess(query,snapshot,clock.instant()).stream()
            .filter(a->a.truth()==Truth.TRUE && !a.synthetic() && a.validUntil()!=null && clock.millis()<a.validUntil().toEpochMilli()).toList();
    }
    private static DialogueProposal.Destination destination(Place p) {return new DialogueProposal.Destination(p.name(),p.latitude(),p.longitude(),DialogueProposal.CoordinateSystem.valueOf(p.coordinateSystem()));}
    private static BusinessDomainPolicy.Decision error(String text,String code) {return new BusinessDomainPolicy.Decision(Map.of(),new DialogueProposal.Error(text,code,DialogueProposal.Completion.NONE));}
    private static BusinessDomainPolicy.Decision retainOnFailure(BusinessDomainPolicy.Input input,BusinessDomainPolicy.Decision result) {
        if(!(result.directive() instanceof DialogueProposal.Error failure))return result;
        var slots=new HashMap<>(input.slots());slots.keySet().removeIf(k->k.startsWith("attribute.poi."));
        return new BusinessDomainPolicy.Decision(slots,new DialogueProposal.AskInfo(
            failure.prompt()+"。已保留原地点条件，旧候选不可执行。请说明要调整的条件或取消请求，不会自动放宽条件。",
            "attribute_conditions",DialogueProposal.AnswerType.TEXT,DialogueProposal.Completion.RETURN_TO_CLOUD));
    }
    private static CompletableFuture<Optional<BusinessDomainPolicy.Decision>> ready(BusinessDomainPolicy.Decision decision){return CompletableFuture.completedFuture(Optional.of(decision));}
    private CompletableFuture<Optional<BusinessDomainPolicy.Decision>> read(CompletableFuture<Snapshot> pending,Function<Snapshot,BusinessDomainPolicy.Decision> convert) {
        return read(pending,convert,Function.identity());
    }
    private CompletableFuture<Optional<BusinessDomainPolicy.Decision>> read(CompletableFuture<Snapshot> pending,Function<Snapshot,BusinessDomainPolicy.Decision> convert,
                                                                          Function<BusinessDomainPolicy.Decision,BusinessDomainPolicy.Decision> finish) {
        Objects.requireNonNull(pending);
        var output=new CompletableFuture<Optional<BusinessDomainPolicy.Decision>>() {
            @Override public boolean cancel(boolean interrupt){boolean changed=super.cancel(interrupt);if(changed)pending.cancel(interrupt);return changed;}
        };
        pending.whenComplete((snapshot,failure)->{
            if(output.isDone())return;
            BusinessDomainPolicy.Decision result;
            try {result=failure==null?convert.apply(snapshot):error("地点属性来源暂时不可用，请重新搜索确认","ATTRIBUTE_UNAVAILABLE");}
            catch(RuntimeException invalid){result=error("地点核验信息无效，请重新搜索确认","ATTRIBUTE_INVALID");}
            try {output.complete(Optional.of(finish.apply(result)));}
            catch(RuntimeException invalid){output.complete(Optional.of(error("地点确认状态无效，请重新搜索","ATTRIBUTE_INVALID")));}
        });
        return output;
    }
}
