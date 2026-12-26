package com.autovoice.server.businessdialogue;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.DialogueProposal;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;

import com.autovoice.server.contracts.dialogue.BusinessDialogue.BusinessContext;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEvent;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEventResult;
import com.autovoice.server.contracts.*;
import com.autovoice.server.safety.ContentSafety;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/** Owns business state; all domain/network reads run outside this runtime's transition monitor. */
public final class BusinessDialogueService implements BusinessDialogue {
    private record Binding(String connectionId,BusinessTaskStore.Connection connection) implements SessionContext.Attribute {}
    private record Prepared(DialogueProposal wire,BusinessTaskStore.Proposal stored,BusinessDomainPolicy.Decision decision,boolean staged) {
        Prepared stagedCopy(){return new Prepared(wire,stored,decision,true);}
    }
    private record ExecutionClaim(String proposalId,String commandId) {}
    private record ExecutionReceipt(DialogueEvent.ExecutionResult result,long expiresAt) {}
    private record Memo(DialogueEvent input,CompletableFuture<EventResponse> result,long expiresAt) {}
    private static final class Runtime {
        final Binding binding;
        final Map<String,Prepared> proposals=new HashMap<>();
        final Map<String,Prepared> adopted=new HashMap<>();
        final Map<String,Memo> events=new LinkedHashMap<>();
        final Map<String,Memo> closes=new HashMap<>();
        final Map<String,ExecutionClaim> executionClaims=new HashMap<>();
        final Map<String,ExecutionReceipt> executions=new HashMap<>();
        final Set<String> blockedExpectations=new HashSet<>();
        int inFlight;
        Runtime(Binding binding){this.binding=binding;}
    }
    private final BusinessTaskStore store;
    private final List<BusinessDomainPolicy> policies;
    private final Clock clock;
    private final long ttlMs;
    private final int maxDrafts,maxEvents;
    private final Map<Binding,Runtime> runtimes=new HashMap<>();

    public BusinessDialogueService(List<BusinessDomainPolicy> policies) {
        this(new BusinessTaskStore(Clock.systemUTC(),Duration.ofMinutes(5),Duration.ofMinutes(2),256,32,64,256),policies,Clock.systemUTC(),Duration.ofMinutes(2),64,128);
    }
    public BusinessDialogueService(BusinessTaskStore store,List<BusinessDomainPolicy> policies,Clock clock,Duration proposalTtl,int maxDrafts,int maxEvents) {
        this.store=Objects.requireNonNull(store);this.policies=List.copyOf(policies);this.clock=Objects.requireNonNull(clock);
        ttlMs=proposalTtl.toMillis();if(ttlMs<=0 || maxDrafts<1 || maxEvents<1)throw new IllegalArgumentException("invalid dialogue limits");
        this.maxDrafts=maxDrafts;this.maxEvents=maxEvents;
        if(policies.stream().map(BusinessDomainPolicy::domain).distinct().count()!=policies.size())throw new IllegalArgumentException("duplicate business domain");
    }
    public boolean available(){return !policies.isEmpty();}
    public synchronized SessionContext connect(SessionContext context,String connectionId) {
        Objects.requireNonNull(context);if(connectionId==null||connectionId.isBlank()||connectionId.length()>128)throw new IllegalArgumentException("invalid connection identity");
        String owner=context.owner().isBlank()?"anonymous":context.owner();
        var connection=store.open(owner,context.sessionId());
        runtimes.entrySet().removeIf(e->e.getKey().connection().owner().equals(owner)&&e.getKey().connection().session().equals(context.sessionId()));
        var binding=new Binding(connectionId,connection);runtimes.put(binding,new Runtime(binding));
        return context.withAttr(ATTR_CONNECTION,binding).withAttr(ATTR_CONTEXT,null);
    }
    public synchronized void disconnect(SessionContext context) {
        var runtime=runtime(context);if(runtime==null)return;
        runtimes.remove(runtime.binding);store.disconnect(runtime.binding.connection());
    }
    public synchronized InputStatus validateInput(SessionContext context,BusinessContext input) {
        var runtime=runtime(context);if(runtime==null)return InputStatus.CONTEXT_MISSING;
        if(input==null)return InputStatus.ACCEPTED;
        var status=store.taskStatus(runtime.binding.connection(),input.businessTaskId());
        if(status!=BusinessTaskStore.Status.ACCEPTED)return inputStatus(status);
        var adopted=runtime.adopted.get(input.businessTaskId());
        if(adopted!=null && adopted.wire().nextRevision()==input.businessRevision()) {
            if(runtime.blockedExpectations.contains(input.businessTaskId()+":"+input.businessRevision()))return InputStatus.ADOPTION_PENDING;
            if(clock.millis()>=adopted.wire().expiresAtMs())return InputStatus.EXPIRED;
            return Objects.equals(adopted.wire().expectationId(),input.expectationId())?InputStatus.ACCEPTED:InputStatus.STALE_REVISION;
        }
        if(adopted!=null && adopted.wire().nextRevision()>input.businessRevision())return InputStatus.STALE_REVISION;
        boolean pending=runtime.proposals.values().stream().anyMatch(p->p.staged()&&p.wire().businessTaskId().equals(input.businessTaskId())&&p.wire().nextRevision()==input.businessRevision()&&Objects.equals(p.wire().expectationId(),input.expectationId())&&clock.millis()<p.wire().expiresAtMs());
        return pending?InputStatus.ADOPTION_PENDING:InputStatus.STALE_REVISION;
    }
    public CompletableFuture<Reply> complete(SessionContext context,String transcript,BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback) {
        Runtime runtime;Prepared previous;BusinessContext fixed;BusinessDomainPolicy policy;
        synchronized(this) { runtime=runtime(context); }
        if(runtime==null)return fallback.apply(context,transcript);
        synchronized(this) {
            Object raw=context.attrs().get(ATTR_CONTEXT);
            try { fixed=raw==null?null:raw instanceof BusinessContext c?c:BusinessContext.parse(raw); }
            catch(IllegalArgumentException invalid){return CompletableFuture.completedFuture(Reply.ofText("业务上下文无效，请重新开始"));}
            var validation=validateInput(context,fixed);
            if(validation!=InputStatus.ACCEPTED)return CompletableFuture.completedFuture(Reply.ofText(validation==InputStatus.ADOPTION_PENDING?"正在确认上一轮，请稍后重试":"业务上下文已失效，请重新开始"));
            previous=fixed==null?null:runtime.adopted.get(fixed.businessTaskId());
            policy=previous==null?policies.stream().filter(p->p.accepts(transcript)).findFirst().orElse(null):policy(previous.wire().domain());
            if(policy!=null) {
                prune(runtime);
                if(runtime.inFlight+runtime.proposals.size()>=maxDrafts)return CompletableFuture.completedFuture(Reply.ofText("业务请求正在处理中，请稍后重试"));
                runtime.inFlight++;
            }
        }
        if(policy==null)return fallback.apply(context.withAttr(ATTR_READ_ONLY,true),transcript);
        var input=new BusinessDomainPolicy.Input(context.withAttr(ATTR_READ_ONLY,true),transcript,previous==null?Map.of():previous.decision().slots(),previous==null?null:previous.wire().directive());
        Optional<BusinessDomainPolicy.Decision> selection=spokenSelection(input);
        DialogueEvent cloudSelection=selection.isEmpty()?spokenCloudEvent(context,fixed,previous,input.transcript()):null;
        CompletableFuture<Optional<BusinessDomainPolicy.Decision>> source;
        try {source=selection.isPresent()?CompletableFuture.completedFuture(selection):cloudSelection!=null?policy.event(input,cloudSelection):policy.prepare(input,fallback);}
        catch(RuntimeException error){source=CompletableFuture.failedFuture(error);}
        var pending=source;
        CompletableFuture<Reply> output=new CompletableFuture<>() {
            @Override public boolean cancel(boolean interrupt){boolean changed=super.cancel(interrupt);if(changed)pending.cancel(interrupt);return changed;}
        };
        source.whenComplete((decision,error)->{
            synchronized(this) { runtime.inFlight--; }
            if(output.isDone())return;
            if (ContentSafetyPolicy.Blocked.causedBy(error)
                    || (decision != null && decision.filter(ContentSafety::blockedPayload).isPresent())) {
                output.complete(Reply.ofText(ContentSafety.REFUSAL));
                return;
            }
            if(error!=null){output.complete(Reply.ofText("业务查询暂时失败，请稍后重试"));return;}
            if(decision==null||decision.isEmpty()) {
                CompletableFuture<Reply> legacy;
                try {legacy=fallback.apply(context.withAttr(ATTR_READ_ONLY,true),transcript);}catch(RuntimeException ex){output.completeExceptionally(ex);return;}
                legacy.whenComplete((reply,failure)->{if(failure!=null)output.completeExceptionally(failure);else output.complete(reply);});return;
            }
            Reply preparedReply;
            synchronized(this) {
                if(output.isDone())return;
                try {
                    var proposal=prepare(runtime,context,fixed,policy.domain(),decision.get(),selection.isPresent() ||
                        cloudSelection!=null && revalidatedChoice(input.expectation(),cloudSelection,decision.get()));
                    preparedReply=proposal==null?Reply.ofText("业务上下文已失效，请重新开始"):Reply.ofDialogue(proposal);
                } catch(RuntimeException invalid) {
                    preparedReply=Reply.ofText("业务结果无效，请重新开始");
                }
            }
            output.complete(preparedReply);
        });
        source.orTimeout(ttlMs,java.util.concurrent.TimeUnit.MILLISECONDS);
        return output;
    }
    public synchronized boolean stage(SessionContext context,DialogueProposal proposal) {
        var runtime=runtime(context);if(runtime==null||proposal==null)return false;prune(runtime);
        var prepared=runtime.proposals.get(proposal.proposalId());
        if(prepared==null||!prepared.wire().equals(proposal)||clock.millis()>=proposal.expiresAtMs())return false;
        String claim=proposal.businessTaskId()+":"+proposal.baseRevision();
        if(proposal.directive() instanceof DialogueProposal.Execute && !runtime.executionClaims.containsKey(claim) && runtime.executionClaims.size()+runtime.executions.size()>=maxEvents)return false;
        if(proposal.directive() instanceof DialogueProposal.Execute && runtime.executionClaims.containsKey(claim)&&!runtime.executionClaims.get(claim).proposalId().equals(proposal.proposalId()))return false;
        if(store.stage(runtime.binding.connection(),prepared.stored())!=BusinessTaskStore.Status.ACCEPTED)return false;
        runtime.proposals.put(proposal.proposalId(),prepared.stagedCopy());
        if(proposal.baseRevision()>0)runtime.blockedExpectations.add(claim);
        if(proposal.directive() instanceof DialogueProposal.Execute)runtime.executionClaims.put(claim,new ExecutionClaim(proposal.proposalId(),((DialogueProposal.Execute)proposal.directive()).command().commandId()));
        return true;
    }
    public CompletableFuture<EventResponse> event(SessionContext context,DialogueEvent event) {
        Runtime runtime;Memo memo;Prepared current;BusinessDomainPolicy policy;
        synchronized(this) {
            runtime=runtime(context);
            if(runtime==null||!Objects.equals(context.sessionId(),event.sessionId()))return done(event,DialogueEventResult.Status.CONTEXT_MISSING,null,null);
            prune(runtime);
            memo=runtime.events.get(event.eventId());if(memo==null)memo=runtime.closes.get(event.eventId());
            if(memo!=null)return memo.input().equals(event)?memo.result():done(event,DialogueEventResult.Status.EVENT_CONFLICT,null,null);
            boolean priority=event.event()==DialogueEvent.Type.CLOSE && store.taskStatus(runtime.binding.connection(),event.businessTaskId())==BusinessTaskStore.Status.ACCEPTED;
            if(runtime.events.size()>=maxEvents && (!priority||runtime.closes.size()>=maxDrafts))return done(event,DialogueEventResult.Status.BUSY,null,null);
            memo=new Memo(event,new CompletableFuture<>(),clock.millis()+ttlMs);
            (runtime.events.size()<maxEvents?runtime.events:runtime.closes).put(event.eventId(),memo);
            if(event.event()==DialogueEvent.Type.CLOSE) {
                var status=store.close(runtime.binding.connection(),event.businessTaskId());
                if (status == BusinessTaskStore.Status.ACCEPTED) {
                    runtime.proposals.values().removeIf(p -> p.wire().businessTaskId().equals(event.businessTaskId()));
                }
                complete(memo,event,status(status),null,null);return memo.result();
            }
            if(event.event()==DialogueEvent.Type.ADOPT_PROPOSAL || event.event()==DialogueEvent.Type.EXECUTION_RESULT) {
                adopt(runtime,memo,event);return memo.result();
            }
            if(acknowledgeRecordedChoice(runtime,memo,event))return memo.result();
            var status=store.taskStatus(runtime.binding.connection(),event.businessTaskId());
            current=runtime.adopted.get(event.businessTaskId());
            if(status!=BusinessTaskStore.Status.ACCEPTED || current==null) {complete(memo,event,status(status==BusinessTaskStore.Status.ACCEPTED?BusinessTaskStore.Status.CONTEXT_MISSING:status),null,null);return memo.result();}
            if(clock.millis()>=current.wire().expiresAtMs()){complete(memo,event,DialogueEventResult.Status.EXPIRED,null,null);return memo.result();}
            if(current.wire().nextRevision()!=event.baseRevision()||!Objects.equals(current.wire().expectationId(),event.expectationId())) {complete(memo,event,DialogueEventResult.Status.STALE_REVISION,null,null);return memo.result();}
            if(runtime.blockedExpectations.contains(event.businessTaskId()+":"+event.baseRevision()) || runtime.executionClaims.containsKey(event.businessTaskId()+":"+event.baseRevision())){complete(memo,event,DialogueEventResult.Status.BUSY,null,null);return memo.result();}
            var directive=current.wire().directive();
            if(event.event()==DialogueEvent.Type.SELECT) {
                if(!(directive instanceof DialogueProposal.Select select)||!select.candidateSetId().equals(event.candidateSetId())||select.candidates().stream().noneMatch(c->c.candidateId().equals(event.candidateId()))) {complete(memo,event,DialogueEventResult.Status.INVALID_REQUEST,null,null);return memo.result();}
                if(select.completion()==DialogueProposal.Completion.LOCAL_EXECUTE) {
                    var candidate=select.candidates().stream().filter(c->c.candidateId().equals(event.candidateId())).findFirst().orElseThrow();
                    localChoice(runtime,memo,current,candidate.command());return memo.result();
                }
            } else if(event.event()==DialogueEvent.Type.CONFIRM || event.event()==DialogueEvent.Type.REJECT) {
                if(!(directive instanceof DialogueProposal.Confirm confirm)||!confirm.objectId().equals(event.objectId())){complete(memo,event,DialogueEventResult.Status.INVALID_REQUEST,null,null);return memo.result();}
                if(event.event()==DialogueEvent.Type.REJECT){store.close(runtime.binding.connection(),event.businessTaskId());complete(memo,event,DialogueEventResult.Status.ACCEPTED,null,event.baseRevision());return memo.result();}
                if(confirm.completion()==DialogueProposal.Completion.LOCAL_EXECUTE){localChoice(runtime,memo,current,confirm.command());return memo.result();}
            }
            policy=policy(current.wire().domain());
        }
        var capturedMemo=memo;var capturedCurrent=current;
        CompletableFuture<Optional<BusinessDomainPolicy.Decision>> pending;
        try {pending=policy.event(new BusinessDomainPolicy.Input(context.withAttr(ATTR_READ_ONLY,true),"",current.decision().slots(),current.wire().directive()),event);}
        catch(RuntimeException failure){pending=CompletableFuture.failedFuture(failure);}
        pending.whenComplete((decision,error)->{
            boolean denied = ContentSafetyPolicy.Blocked.causedBy(error)
                    || (decision != null && decision.filter(ContentSafety::blockedPayload).isPresent());
            synchronized(this) {
                if (denied) {
                    // Event responses need a revision-bound directive. Never stage the original command.
                    var refusal = new DialogueProposal.Error(ContentSafety.REFUSAL, "UNSUPPORTED", DialogueProposal.Completion.NONE);
                    eventDecision(runtime, context, capturedMemo, capturedCurrent,
                            new BusinessDomainPolicy.Decision(Map.of(), refusal), false);
                } else if(error!=null||decision==null||decision.isEmpty())complete(capturedMemo,event,DialogueEventResult.Status.INVALID_REQUEST,null,null);
                else eventDecision(runtime,context,capturedMemo,capturedCurrent,decision.get(),
                    revalidatedChoice(capturedCurrent.wire().directive(),event,decision.get()));
            }
        });
        pending.orTimeout(ttlMs,java.util.concurrent.TimeUnit.MILLISECONDS);
        return memo.result();
    }
    private void eventDecision(Runtime runtime,SessionContext context,Memo memo,Prepared current,BusinessDomainPolicy.Decision decision,boolean executionAuthorized) {
        var event=memo.input();var fixed=new BusinessContext(event.businessTaskId(),event.baseRevision(),event.expectationId());
        try {
            var proposal=prepare(runtime,context,fixed,current.wire().domain(),decision,executionAuthorized);
            complete(memo,event,proposal==null?DialogueEventResult.Status.STALE_REVISION:DialogueEventResult.Status.ACCEPTED,proposal,event.baseRevision());
        } catch(RuntimeException invalid) {
            complete(memo,event,DialogueEventResult.Status.INVALID_REQUEST,null,null);
        }
    }
    /** Receipt and choice may arrive on different transport workers; acknowledge historical facts only. */
    private boolean acknowledgeRecordedChoice(Runtime runtime,Memo memo,DialogueEvent event) {
        var claim=runtime.executionClaims.get(event.businessTaskId()+":"+event.baseRevision());
        if(claim==null)return false;
        var prepared=runtime.proposals.get(claim.proposalId());
        if(prepared==null||!Objects.equals(prepared.wire().expectationId(),event.expectationId()))return false;
        DialogueProposal.Command command=null;
        if(event.event()==DialogueEvent.Type.SELECT && prepared.wire().directive() instanceof DialogueProposal.Select select
                && select.completion()==DialogueProposal.Completion.LOCAL_EXECUTE && select.candidateSetId().equals(event.candidateSetId()))
            command=select.candidates().stream().filter(c->c.candidateId().equals(event.candidateId())).map(DialogueProposal.Candidate::command).findFirst().orElse(null);
        if(event.event()==DialogueEvent.Type.CONFIRM && prepared.wire().directive() instanceof DialogueProposal.Confirm confirm
                && confirm.completion()==DialogueProposal.Completion.LOCAL_EXECUTE && confirm.objectId().equals(event.objectId()))command=confirm.command();
        if(command==null)return false;
        complete(memo,event,claim.commandId().equals(command.commandId())?DialogueEventResult.Status.DUPLICATE:DialogueEventResult.Status.EVENT_CONFLICT,null,prepared.wire().nextRevision());
        return true;
    }
    private void localChoice(Runtime runtime,Memo memo,Prepared current,DialogueProposal.Command command) {
        var event=memo.input();
        if(runtime.executionClaims.size()+runtime.executions.size()>=maxEvents){complete(memo,event,DialogueEventResult.Status.BUSY,null,null);return;}
        runtime.executionClaims.put(event.businessTaskId()+":"+event.baseRevision(),new ExecutionClaim(current.wire().proposalId(),command.commandId()));
        publish(memo,new EventResponse(new DialogueEventResult(event.eventId(),event.businessTaskId(),DialogueEventResult.Status.ACCEPTED,current.wire().proposalId(),current.wire().nextRevision()),null));
    }
    private void adopt(Runtime runtime,Memo memo,DialogueEvent event) {
        var prepared=runtime.proposals.get(event.proposalId());
        if(prepared==null||!prepared.staged()||!prepared.wire().businessTaskId().equals(event.businessTaskId())){complete(memo,event,DialogueEventResult.Status.CONTEXT_MISSING,null,null);return;}
        var wire=prepared.wire();
        if(clock.millis()>=wire.expiresAtMs()){complete(memo,event,DialogueEventResult.Status.EXPIRED,null,null);return;}
        boolean execution=event.event()==DialogueEvent.Type.EXECUTION_RESULT;
        if(!execution && event.baseRevision()==wire.baseRevision()
                && runtime.executionClaims.values().stream().anyMatch(claim->claim.proposalId().equals(wire.proposalId())
                    && runtime.executions.containsKey(wire.businessTaskId()+":"+claim.commandId()))) {
            publish(memo,new EventResponse(new DialogueEventResult(event.eventId(),event.businessTaskId(),
                    DialogueEventResult.Status.DUPLICATE,event.proposalId(),wire.nextRevision()),null));
            return;
        }
        if(execution) {
            var command=executionCommand(wire.directive(),event.commandId());
            if(command==null){complete(memo,event,DialogueEventResult.Status.INVALID_REQUEST,null,null);return;}
            if(event.baseRevision()!=wire.baseRevision()&&event.baseRevision()!=wire.nextRevision()){complete(memo,event,DialogueEventResult.Status.STALE_REVISION,null,null);return;}
            String claimKey=wire.businessTaskId()+":"+(wire.directive() instanceof DialogueProposal.Execute?wire.baseRevision():wire.nextRevision());
            var claim=runtime.executionClaims.get(claimKey);
            if(claim!=null&&!claim.commandId().equals(event.commandId())){complete(memo,event,DialogueEventResult.Status.EVENT_CONFLICT,null,null);return;}
            var known=runtime.executions.get(event.businessTaskId()+":"+event.commandId());
            if(known!=null) {
                if(known.result()==event.result()){complete(memo,event,DialogueEventResult.Status.DUPLICATE,null,wire.nextRevision());return;}
                if(known.result()!=DialogueEvent.ExecutionResult.UNKNOWN){complete(memo,event,DialogueEventResult.Status.EVENT_CONFLICT,null,wire.nextRevision());return;}
                runtime.executions.put(event.businessTaskId()+":"+event.commandId(),new ExecutionReceipt(event.result(),wire.expiresAtMs()));
                finishExecution(runtime,wire,event.result());
                complete(memo,event,DialogueEventResult.Status.ACCEPTED,null,wire.nextRevision());return;
            }
            if(claim==null && runtime.executionClaims.size()+runtime.executions.size()>=maxEvents){complete(memo,event,DialogueEventResult.Status.BUSY,null,null);return;}
        }
        // Device receipts normally carry the adopted nextRevision. A lost ADOPT may be
        // merged using the stored proposal base, never a client-selected current revision.
        long adoptionBase=execution?wire.baseRevision():event.baseRevision();
        var receipt=store.adopt(runtime.binding.connection(),event.eventId(),event.businessTaskId(),event.proposalId(),adoptionBase);
        if(receipt.status()==BusinessTaskStore.Status.ACCEPTED) {
            var snapshot=store.snapshot(runtime.binding.connection(),event.businessTaskId());
            if(snapshot.isPresent()&&snapshot.get().revision()==wire.nextRevision()) {
                runtime.adopted.put(event.businessTaskId(),prepared);
                runtime.blockedExpectations.remove(event.businessTaskId()+":"+wire.baseRevision());
                if(wire.directive() instanceof DialogueProposal.Result || wire.directive() instanceof DialogueProposal.Error)store.close(runtime.binding.connection(),event.businessTaskId());
            }
            if(execution) {
                runtime.executions.put(event.businessTaskId()+":"+event.commandId(),new ExecutionReceipt(event.result(),wire.expiresAtMs()));
                String claim=wire.businessTaskId()+":"+(wire.directive() instanceof DialogueProposal.Execute?wire.baseRevision():wire.nextRevision());
                runtime.executionClaims.put(claim,new ExecutionClaim(wire.proposalId(),event.commandId()));
                finishExecution(runtime,wire,event.result());
            }
        }
        publish(memo,new EventResponse(new DialogueEventResult(event.eventId(),event.businessTaskId(),status(receipt.status()),event.proposalId(),receipt.committedRevision()),null));
    }
    private void finishExecution(Runtime runtime,DialogueProposal wire,DialogueEvent.ExecutionResult result) {
        var snapshot=store.snapshot(runtime.binding.connection(),wire.businessTaskId());
        boolean replacementStaged=runtime.proposals.values().stream().anyMatch(p->p.staged()
                && p.wire().businessTaskId().equals(wire.businessTaskId())
                && p.wire().baseRevision()>=wire.nextRevision());
        if(result!=DialogueEvent.ExecutionResult.UNKNOWN && !replacementStaged
                && snapshot.isPresent() && snapshot.get().revision()==wire.nextRevision())
            store.close(runtime.binding.connection(),wire.businessTaskId());
    }
    private static DialogueProposal.Command executionCommand(DialogueProposal.Directive directive,String id) {
        if(directive instanceof DialogueProposal.Execute execute)return execute.command().commandId().equals(id)?execute.command():null;
        if(directive instanceof DialogueProposal.Confirm confirm && confirm.completion()==DialogueProposal.Completion.LOCAL_EXECUTE)return confirm.command().commandId().equals(id)?confirm.command():null;
        if(directive instanceof DialogueProposal.Select select && select.completion()==DialogueProposal.Completion.LOCAL_EXECUTE)return select.candidates().stream().map(DialogueProposal.Candidate::command).filter(c->c.commandId().equals(id)).findFirst().orElse(null);
        return null;
    }
    /** Evidence reads can approve only the exact command the user explicitly selected/confirmed. */
    private static boolean revalidatedChoice(DialogueProposal.Directive previous,DialogueEvent event,BusinessDomainPolicy.Decision decision) {
        if(!(decision.directive() instanceof DialogueProposal.Execute execute))return false;
        if(previous instanceof DialogueProposal.Confirm confirm && confirm.completion()==DialogueProposal.Completion.RETURN_TO_CLOUD
                && event.event()==DialogueEvent.Type.CONFIRM && confirm.objectId().equals(event.objectId()))
            return execute.command().equals(confirm.command());
        if(previous instanceof DialogueProposal.Select select && select.completion()==DialogueProposal.Completion.RETURN_TO_CLOUD
                && event.event()==DialogueEvent.Type.SELECT && select.candidateSetId().equals(event.candidateSetId()))
            return select.candidates().stream().anyMatch(candidate->candidate.candidateId().equals(event.candidateId())&&execute.command().equals(candidate.command()));
        return false;
    }
    private DialogueProposal prepare(Runtime runtime,SessionContext context,BusinessContext fixed,String domain,BusinessDomainPolicy.Decision decision,boolean executionAuthorized) {
        if(decision.directive() instanceof DialogueProposal.Execute && !executionAuthorized)return null;
        long expiresAt=Math.min(clock.millis()+ttlMs,decision.validUntilMs());
        // A late execution proposal cannot extend the user's original offer/confirmation lease.
        if(decision.directive() instanceof DialogueProposal.Execute && fixed!=null) {
            var previous=runtime.adopted.get(fixed.businessTaskId());
            if(previous==null)return null;
            expiresAt=Math.min(expiresAt,previous.wire().expiresAtMs());
        }
        if(expiresAt<=clock.millis())return null;
        if(runtime(context)!=runtime||validateInput(context,fixed)!=InputStatus.ACCEPTED)return null;prune(runtime);
        if(runtime.proposals.size()>=maxDrafts)return null;
        String expectation=UUID.randomUUID().toString();
        var stored=store.draft(runtime.binding.connection(),fixed==null?null:fixed.businessTaskId(),fixed==null?0:fixed.businessRevision(),decision.slots(),expectation);
        if(stored.status()!=BusinessTaskStore.Status.ACCEPTED)return null;
        var p=stored.proposal();
        boolean interactive=decision.directive() instanceof DialogueProposal.AskInfo||decision.directive() instanceof DialogueProposal.Select||decision.directive() instanceof DialogueProposal.Confirm;
        var wire=new DialogueProposal(p.businessTaskId(),p.baseRevision(),p.nextRevision(),p.proposalId(),interactive?expectation:null,domain,expiresAt,decision.directive());
        runtime.proposals.put(p.proposalId(),new Prepared(wire,p,decision,false));return wire;
    }
    private Runtime runtime(SessionContext context) {
        if(context==null||!(context.attrs().get(ATTR_CONNECTION) instanceof Binding binding))return null;
        var runtime=runtimes.get(binding);
        if(runtime==null||!store.isLive(binding.connection())||!binding.connection().session().equals(context.sessionId())||!binding.connection().owner().equals(context.owner().isBlank()?"anonymous":context.owner()))return null;
        return runtime;
    }
    private void prune(Runtime runtime) {
        long now=clock.millis();runtime.proposals.values().removeIf(p->now>=p.wire().expiresAtMs());
        runtime.events.values().removeIf(e->now>=e.expiresAt()&&e.result().isDone());runtime.closes.values().removeIf(e->now>=e.expiresAt()&&e.result().isDone());
        runtime.adopted.values().removeIf(p->store.taskStatus(runtime.binding.connection(),p.wire().businessTaskId())!=BusinessTaskStore.Status.ACCEPTED);
        runtime.executionClaims.entrySet().removeIf(e->!runtime.proposals.containsKey(e.getValue().proposalId()));
        runtime.executions.values().removeIf(e->now>=e.expiresAt());
        runtime.blockedExpectations.removeIf(key->runtime.proposals.values().stream().noneMatch(p->p.staged() && key.equals(p.wire().businessTaskId()+":"+p.wire().baseRevision())));
    }
    private BusinessDomainPolicy policy(String domain){return policies.stream().filter(p->p.domain().equals(domain)).findFirst().orElseThrow();}
    private static Optional<BusinessDomainPolicy.Decision> spokenSelection(BusinessDomainPolicy.Input input) {
        if(input.expectation() instanceof DialogueProposal.Select select && select.completion()==DialogueProposal.Completion.LOCAL_EXECUTE) {
            var candidate=spokenCandidate(select,input.transcript());
            if(candidate!=null)return Optional.of(new BusinessDomainPolicy.Decision(input.slots(),new DialogueProposal.Execute("开始导航到"+candidate.label(),candidate.command(),DialogueProposal.Completion.LOCAL_EXECUTE)));
        }
        if(input.expectation() instanceof DialogueProposal.Confirm confirm && confirm.completion()==DialogueProposal.Completion.LOCAL_EXECUTE && confirmation(input.transcript()))return Optional.of(new BusinessDomainPolicy.Decision(input.slots(),new DialogueProposal.Execute(confirm.prompt(),confirm.command(),DialogueProposal.Completion.LOCAL_EXECUTE)));
        return Optional.empty();
    }
    private static DialogueEvent spokenCloudEvent(SessionContext context,BusinessContext fixed,Prepared previous,String transcript) {
        if(fixed==null||previous==null)return null;
        if(previous.wire().directive() instanceof DialogueProposal.Select select && select.completion()==DialogueProposal.Completion.RETURN_TO_CLOUD) {
            var candidate=spokenCandidate(select,transcript);
            if(candidate!=null)return new DialogueEvent(context.sessionId(),UUID.randomUUID().toString(),DialogueEvent.Type.SELECT,fixed.businessTaskId(),fixed.businessRevision(),null,fixed.expectationId(),select.candidateSetId(),candidate.candidateId(),null,null,null,null);
        }
        if(previous.wire().directive() instanceof DialogueProposal.Confirm confirm && confirm.completion()==DialogueProposal.Completion.RETURN_TO_CLOUD && confirmation(transcript))return new DialogueEvent(context.sessionId(),UUID.randomUUID().toString(),DialogueEvent.Type.CONFIRM,fixed.businessTaskId(),fixed.businessRevision(),null,fixed.expectationId(),null,null,confirm.objectId(),null,null,null);
        return null;
    }
    private static boolean confirmation(String text){return Set.of("确认","确定","是","好的").contains(normalizeChoice(text));}
    private static String normalizeChoice(String text){return text==null?"":text.replaceAll("\\s", "").replaceAll("^[。！？!?.，,]+|[。！？!?.，,]+$","");}
    private static DialogueProposal.Candidate spokenCandidate(DialogueProposal.Select select,String text) {
        String normalized=normalizeChoice(text);
        var exact=select.candidates().stream().filter(c->normalizeChoice(c.label()).equals(normalized)).toList();
        if(exact.size()==1)return exact.getFirst();
        var matcher=java.util.regex.Pattern.compile("^(?:我选|选择|选|就)?第?([0-9]{1,2}|[一二两三四五六七八九十]{1,3})(?:个|家|号)?(?:吧)?$").matcher(normalized);
        if(!matcher.matches())return null;
        String token=matcher.group(1);int ordinal;
        if(token.matches("[0-9]+"))ordinal=Integer.parseInt(token);
        else if("二十".equals(token))ordinal=20;
        else if("十".equals(token))ordinal=10;
        else if(token.startsWith("十")&&token.length()==2&&"一二三四五六七八九".contains(token.substring(1)))ordinal=10+"一二三四五六七八九".indexOf(token.substring(1))+1;
        else ordinal="两".equals(token)?2:"一二三四五六七八九".indexOf(token)+1;
        return ordinal>=1&&ordinal<=20&&ordinal<=select.candidates().size()?select.candidates().get(ordinal-1):null;
    }
    private static InputStatus inputStatus(BusinessTaskStore.Status status){return switch(status){case ACCEPTED->InputStatus.ACCEPTED;case STALE_REVISION->InputStatus.STALE_REVISION;case TASK_CLOSED->InputStatus.TASK_CLOSED;case EXPIRED->InputStatus.EXPIRED;default->InputStatus.CONTEXT_MISSING;};}
    private static DialogueEventResult.Status status(BusinessTaskStore.Status status){return DialogueEventResult.Status.valueOf(status.name());}
    private static CompletableFuture<EventResponse> done(DialogueEvent event,DialogueEventResult.Status status,DialogueProposal proposal,Long revision){return CompletableFuture.completedFuture(new EventResponse(new DialogueEventResult(event.eventId(),event.businessTaskId(),status,proposal==null?null:proposal.proposalId(),revision),proposal));}
    private static void complete(Memo memo,DialogueEvent event,DialogueEventResult.Status status,DialogueProposal proposal,Long revision){publish(memo,new EventResponse(new DialogueEventResult(event.eventId(),event.businessTaskId(),status,proposal==null?null:proposal.proposalId(),revision),proposal));}
    // Publish after the synchronous transition; arbitrary consumers never execute on its monitor.
    private static void publish(Memo memo,EventResponse response){CompletableFuture.runAsync(()->memo.result().complete(response));}
}
