package com.autovoice.server.contracts.dialogue;

import com.fasterxml.jackson.annotation.JsonInclude;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import static com.autovoice.server.contracts.dialogue.DialogueWire.*;

/** Immutable proposal. Receiving or adopting this value never executes a command. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DialogueProposal(String businessTaskId, long baseRevision, long nextRevision,
        String proposalId, String expectationId, String domain, long expiresAtMs, Directive directive) {
    public DialogueProposal {
        id(businessTaskId); integer(baseRevision); integer(nextRevision); id(proposalId); id(domain);
        if(nextRevision!=baseRevision+1) throw bad("nextRevision must equal baseRevision + 1");
        if(integer(expiresAtMs)==0) throw bad("expiry must be positive");
        Objects.requireNonNull(directive,"directive");
        if(expectationId!=null) id(expectationId);
        if(directive instanceof AskInfo || directive instanceof Select || directive instanceof Confirm) id(expectationId);
        // Directly constructed values obey the same complete payload bound as decoded values.
        node(java.util.Map.of("businessTaskId",businessTaskId,"baseRevision",baseRevision,"nextRevision",nextRevision,
                "proposalId",proposalId,"domain",domain,"expiresAtMs",expiresAtMs,"directive",directive,
                "expectationId",expectationId==null?"":expectationId));
    }
    public enum Completion { RETURN_TO_CLOUD, LOCAL_EXECUTE, NONE }
    public enum AnswerType { PLACE, CITY, DATE, TEXT }
    public enum CoordinateSystem { WGS84, GCJ02 }
    public sealed interface Directive permits AskInfo, Select, Confirm, Execute, Result, Error {
        @JsonProperty("type") String type();
        String prompt();
        Completion completion();
    }
    public record AskInfo(String prompt,String slot,AnswerType answerType,Completion completion) implements Directive {
        public AskInfo { validatePrompt(prompt); id(slot); Objects.requireNonNull(answerType); requireCompletion(completion,Completion.RETURN_TO_CLOUD); }
        public String type(){return "ASK_INFO";}
    }
    public record Select(String prompt,String candidateSetId,List<Candidate> candidates,Completion completion) implements Directive {
        public Select {
            validatePrompt(prompt); id(candidateSetId); interactiveCompletion(completion);
            candidates=List.copyOf(candidates);
            if(candidates.isEmpty() || candidates.size()>20) throw bad("candidate count");
            var identities=new HashSet<String>(); var commands=new HashSet<String>();
            for(var candidate:candidates) {
                if(!identities.add(candidate.candidateId())) throw bad("duplicate candidateId");
                if(completion==Completion.LOCAL_EXECUTE && candidate.command()==null) throw bad("candidate command required");
                if(completion==Completion.LOCAL_EXECUTE && candidate.command()!=null && !commands.add(candidate.command().commandId())) throw bad("duplicate commandId");
            }
        }
        public String type(){return "SELECT";}
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Confirm(String prompt,String objectId,Command command,Completion completion) implements Directive {
        public Confirm { validatePrompt(prompt);id(objectId);interactiveCompletion(completion);if(completion==Completion.LOCAL_EXECUTE && command==null)throw bad("command required"); }
        public String type(){return "CONFIRM";}
    }
    public record Execute(String prompt,Command command,Completion completion) implements Directive {
        public Execute { validatePrompt(prompt);Objects.requireNonNull(command);requireCompletion(completion,Completion.LOCAL_EXECUTE); }
        public String type(){return "EXECUTE";}
    }
    public record Result(String prompt,Completion completion) implements Directive {
        public Result { validatePrompt(prompt);requireCompletion(completion,Completion.NONE); }
        public String type(){return "RESULT";}
    }
    public record Error(String prompt,String code,Completion completion) implements Directive {
        public Error { validatePrompt(prompt);id(code);requireCompletion(completion,Completion.NONE); }
        public String type(){return "ERROR";}
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Candidate(String candidateId,String label,Command command) {
        public Candidate { id(candidateId);text(label,"label",512); }
    }
    public record Command(String commandId,String type,Destination destination,
                          @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Destination> waypoints) {
        public Command(String commandId,String type,Destination destination){this(commandId,type,destination,List.of());}
        public Command {
            id(commandId);Objects.requireNonNull(destination);waypoints=List.copyOf(waypoints);
            if (!("NAVIGATE".equals(type)&&waypoints.isEmpty()) &&
                !("NAVIGATE_TRIP".equals(type)&&!waypoints.isEmpty()&&waypoints.size()<=4)) throw bad("command type or stop count");
            var places=new HashSet<String>();
            for(var point:java.util.stream.Stream.concat(waypoints.stream(),java.util.stream.Stream.of(destination)).toList())
                if(!places.add(point.coordinateSystem()+":"+point.latitude()+":"+point.longitude()))throw bad("duplicate trip point");
        }
    }
    public record Destination(String label,double latitude,double longitude,CoordinateSystem coordinateSystem) {
        public Destination { text(label,"label",512);if(!Double.isFinite(latitude)||!Double.isFinite(longitude)||Math.abs(latitude)>90||Math.abs(longitude)>180)throw bad("coordinates");Objects.requireNonNull(coordinateSystem); }
    }
    private static void validatePrompt(String prompt){text(prompt,"prompt",2048);}
    private static void requireCompletion(Completion actual,Completion expected){if(actual!=expected)throw bad("completion");}
    private static void interactiveCompletion(Completion value){if(value!=Completion.LOCAL_EXECUTE && value!=Completion.RETURN_TO_CLOUD)throw bad("completion");}
    public static DialogueProposal parse(Object value) {
        JsonNode n=node(value);
        fields(n,"businessTaskId","baseRevision","nextRevision","proposalId","expectationId","domain","expiresAtMs","directive");
        return new DialogueProposal(id(n,"businessTaskId"),integer(n,"baseRevision"),integer(n,"nextRevision"),id(n,"proposalId"),optionalId(n,"expectationId"),id(n,"domain"),integer(n,"expiresAtMs"),directive(n.get("directive")));
    }
    private static Directive directive(JsonNode raw) {
        JsonNode n=node(raw);String type=text(n,"type",128);String prompt=text(n,"prompt",2048);
        Completion completion=enumeration(n,"completion",Completion.class);
        return switch(type) {
            case "ASK_INFO" -> {fields(n,"type","prompt","completion","slot","answerType");yield new AskInfo(prompt,id(n,"slot"),enumeration(n,"answerType",AnswerType.class),completion);}
            case "SELECT" -> {
                fields(n,"type","prompt","completion","candidateSetId","candidates");
                JsonNode list=n.get("candidates");if(list==null||!list.isArray()||list.isEmpty()||list.size()>20)throw bad("candidates");
                var items=new java.util.ArrayList<Candidate>();
                for(JsonNode c:list){fields(c,"candidateId","label","command");items.add(new Candidate(id(c,"candidateId"),text(c,"label",512),optionalCommand(c)));}
                yield new Select(prompt,id(n,"candidateSetId"),items,completion);
            }
            case "CONFIRM" -> {fields(n,"type","prompt","completion","objectId","command");yield new Confirm(prompt,id(n,"objectId"),optionalCommand(n),completion);}
            case "EXECUTE" -> {fields(n,"type","prompt","completion","command");yield new Execute(prompt,command(n.get("command")),completion);}
            case "RESULT" -> {fields(n,"type","prompt","completion");yield new Result(prompt,completion);}
            case "ERROR" -> {fields(n,"type","prompt","completion","code");yield new Error(prompt,id(n,"code"),completion);}
            default -> throw bad("directive type");
        };
    }
    private static Command optionalCommand(JsonNode n){return n.has("command")?command(n.get("command")):null;}
    private static Command command(JsonNode n){
        String type=text(n,"type",128);
        if("NAVIGATE".equals(type)){fields(n,"commandId","type","destination");return new Command(id(n,"commandId"),type,destination(n.get("destination")));}
        fields(n,"commandId","type","destination","waypoints");
        JsonNode list=n.get("waypoints");if(list==null||!list.isArray()||list.isEmpty()||list.size()>4)throw bad("waypoints");
        var points=new java.util.ArrayList<Destination>();for(JsonNode point:list)points.add(destination(point));
        return new Command(id(n,"commandId"),type,destination(n.get("destination")),points);
    }
    private static Destination destination(JsonNode d){
        fields(d,"label","latitude","longitude","coordinateSystem");
        if(d.get("latitude")==null||!d.get("latitude").isNumber()||d.get("longitude")==null||!d.get("longitude").isNumber())throw bad("numeric coordinates required");
        return new Destination(text(d,"label",512),d.get("latitude").doubleValue(),d.get("longitude").doubleValue(),enumeration(d,"coordinateSystem",CoordinateSystem.class));
    }
}
