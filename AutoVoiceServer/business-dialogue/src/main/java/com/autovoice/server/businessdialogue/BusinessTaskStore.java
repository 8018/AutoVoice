package com.autovoice.server.businessdialogue;

import java.time.Clock;
import java.time.Duration;
import java.util.*;

/**
 * Cloud-internal, single-active-task store. All transitions are serialized; no external effects
 * run under its monitor. A proposal is an immutable replacement snapshot, not an instruction to
 * execute. The transport must mint a connection after authentication and disconnect it on close.
 * This module deliberately does not advertise or implement the business_dialogue_v1 wire protocol.
 */
public final class BusinessTaskStore {
    public enum Status { ACCEPTED, CONTEXT_MISSING, STALE_REVISION, EVENT_CONFLICT, TASK_CLOSED, EXPIRED, BUSY }
    public record Connection(String owner, String session, String generation) {
        @Override public String toString() { return "BusinessConnection[redacted]"; }
    }
    public record Proposal(String businessTaskId, String proposalId, long baseRevision, long nextRevision) {}
    public record Prepared(Status status, Proposal proposal) {}
    public record Receipt(Status status, String businessTaskId, String proposalId, long committedRevision) {}
    public record Snapshot(long revision, Map<String,String> slots, String expectationId) {
        public Snapshot { slots=Map.copyOf(slots); }
        @Override public String toString() { return "BusinessSnapshot[revision="+revision+", slots=redacted]"; }
    }
    public static final class CapacityException extends IllegalStateException {
        private CapacityException() { super("business connection capacity reached"); }
    }
    private record OwnerSession(String owner, String session) {}
    private record Adoption(String taskId, String proposalId, long baseRevision) {}
    private record RecordedEvent(Adoption input, Receipt receipt, long expiresAt) {}
    private record Pending(Proposal proposal, Snapshot next, long expiresAt) {}
    private record Draft(Pending pending,String previousActive) {}
    private static final class Task {
        final long expiresAt;
        Snapshot adopted=new Snapshot(0,Map.of(),null);
        final Map<String,Pending> pending=new HashMap<>();
        final Map<String,Receipt> committed=new HashMap<>();
        boolean closed;
        Task(long expiresAt) { this.expiresAt=expiresAt; }
    }
    private static final class Session {
        final Connection connection;
        final Map<String,Task> tasks=new HashMap<>();
        final Map<String,RecordedEvent> events=new HashMap<>();
        final Map<String,Draft> drafts=new HashMap<>();
        String activeTask;
        Session(Connection connection) { this.connection=connection; }
    }
    private final Clock clock;
    private final long taskTtlMs, proposalTtlMs;
    private final int maxConnections, maxTasks, maxPending, maxEvents;
    private final Map<OwnerSession,Session> sessions=new HashMap<>();

    public BusinessTaskStore(Clock clock, Duration taskTtl, Duration proposalTtl,
                             int maxConnections, int maxTasks, int maxPending, int maxEvents) {
        this.clock=Objects.requireNonNull(clock);
        this.taskTtlMs=Objects.requireNonNull(taskTtl).toMillis();
        this.proposalTtlMs=Objects.requireNonNull(proposalTtl).toMillis();
        if (taskTtlMs<=0 || proposalTtlMs<=0 || proposalTtlMs>taskTtlMs ||
                maxConnections<=0 || maxTasks<=0 || maxPending<=0 || maxEvents<=0)
            throw new IllegalArgumentException("invalid business store limits");
        this.maxConnections=maxConnections; this.maxTasks=maxTasks;
        this.maxPending=maxPending; this.maxEvents=maxEvents;
    }

    public synchronized Prepared draft(Connection connection,String taskId,long baseRevision,Map<String,String> slots,String expectationId) {
        revision(baseRevision); identifier(expectationId);
        var immutableSlots=validateSlots(slots);
        var session=session(connection);
        if(session==null)return rejected(Status.CONTEXT_MISSING);
        long now=clock.millis();prune(session,now);
        if(session.drafts.size()>=maxPending)return rejected(Status.BUSY);
        long expiresAt=deadline(now,proposalTtlMs);
        if(taskId==null) {
            if(baseRevision!=0)return rejected(Status.STALE_REVISION);
            if(session.tasks.size()>=maxTasks)return rejected(Status.BUSY);
            taskId=UUID.randomUUID().toString();
        } else {
            identifier(taskId);
            var task=session.tasks.get(taskId);
            if(task==null)return rejected(Status.CONTEXT_MISSING);
            if(task.closed)return rejected(Status.TASK_CLOSED);
            if(task.adopted.revision()!=baseRevision)return rejected(Status.STALE_REVISION);
            expiresAt=Math.min(expiresAt,task.expiresAt);
        }
        var proposal=new Proposal(taskId,UUID.randomUUID().toString(),baseRevision,baseRevision+1);
        session.drafts.put(proposal.proposalId(),new Draft(new Pending(proposal,new Snapshot(proposal.nextRevision(),immutableSlots,expectationId),expiresAt),session.activeTask));
        return new Prepared(Status.ACCEPTED,proposal);
    }

    public synchronized Status stage(Connection connection,Proposal proposal) {
        Objects.requireNonNull(proposal);
        var session=session(connection);if(session==null)return Status.CONTEXT_MISSING;
        long now=clock.millis();prune(session,now);
        var existing=session.tasks.get(proposal.businessTaskId());
        if(existing!=null && existing.closed)return Status.TASK_CLOSED;
        if(existing!=null && (existing.pending.containsKey(proposal.proposalId()) || existing.committed.containsKey(proposal.proposalId())))return Status.ACCEPTED;
        var prepared=session.drafts.get(proposal.proposalId());
        if(prepared==null)return Status.CONTEXT_MISSING;
        var draft=prepared.pending();
        if(!draft.proposal().equals(proposal))return Status.CONTEXT_MISSING;
        if(now>=draft.expiresAt())return Status.EXPIRED;
        if(existing==null) {
            if(!Objects.equals(session.activeTask,prepared.previousActive()) || session.tasks.size()>=maxTasks)return Status.BUSY;
            if(proposal.baseRevision()!=0)return Status.STALE_REVISION;
            if(session.activeTask!=null)close(connection,session.activeTask);
            existing=new Task(deadline(now,taskTtlMs));
            session.tasks.put(proposal.businessTaskId(),existing);
            session.activeTask=proposal.businessTaskId();
        }
        if(existing.adopted.revision()!=proposal.baseRevision())return Status.STALE_REVISION;
        existing.pending.values().removeIf(p->now>=p.expiresAt());
        if(existing.pending.size()>=maxPending)return Status.BUSY;
        existing.pending.put(proposal.proposalId(),draft);
        session.drafts.remove(proposal.proposalId());
        return Status.ACCEPTED;
    }

    public synchronized boolean isLive(Connection connection) { return session(connection)!=null; }

    public synchronized Status taskStatus(Connection connection,String taskId) {
        var session=session(connection);if(session==null)return Status.CONTEXT_MISSING;
        var task=session.tasks.get(taskId);
        if(task==null)return Status.CONTEXT_MISSING;
        if(clock.millis()>=task.expiresAt)return Status.EXPIRED;
        return task.closed?Status.TASK_CLOSED:Status.ACCEPTED;
    }

    /** A new transport generation replaces the old one, even if it reuses a logical session ID. */
    public synchronized Connection open(String owner, String session) {
        identifier(owner); identifier(session);
        var key=new OwnerSession(owner,session);
        if (!sessions.containsKey(key) && sessions.size()>=maxConnections) throw new CapacityException();
        var connection=new Connection(owner,session,UUID.randomUUID().toString());
        sessions.put(key,new Session(connection));
        return connection;
    }

    /** Called only after the output permission boundary has accepted this pending proposal. */
    public synchronized Prepared prepare(Connection connection, String taskId, long baseRevision,
                                           Map<String,String> slots, String expectationId) {
        revision(baseRevision); identifier(expectationId);
        var immutableSlots=validateSlots(slots);
        if (taskId!=null) identifier(taskId);
        var session=session(connection);
        if (session==null) return rejected(Status.CONTEXT_MISSING);
        long now=clock.millis(); prune(session,now);
        Task task;
        if (taskId==null) {
            if (baseRevision!=0) return rejected(Status.STALE_REVISION);
            if (session.activeTask!=null || session.tasks.size()>=maxTasks) return rejected(Status.BUSY);
            taskId=UUID.randomUUID().toString();
            task=new Task(deadline(now,taskTtlMs));
            session.tasks.put(taskId,task); session.activeTask=taskId;
        } else {
            task=session.tasks.get(taskId);
            if (task==null) return rejected(Status.CONTEXT_MISSING);
            if (task.closed) return rejected(Status.TASK_CLOSED);
        }
        if (task.adopted.revision()!=baseRevision) return rejected(Status.STALE_REVISION);
        task.pending.values().removeIf(p->now>=p.expiresAt());
        if (task.pending.size()>=maxPending) return rejected(Status.BUSY);
        var proposal=new Proposal(taskId,UUID.randomUUID().toString(),baseRevision,baseRevision+1);
        task.pending.put(proposal.proposalId(),new Pending(proposal,
                new Snapshot(proposal.nextRevision(),immutableSlots,expectationId),
                Math.min(task.expiresAt,deadline(now,proposalTtlMs))));
        return new Prepared(Status.ACCEPTED,proposal);
    }

    public synchronized Receipt adopt(Connection connection, String eventId, String taskId,
                                        String proposalId, long baseRevision) {
        identifier(eventId); identifier(taskId); identifier(proposalId); revision(baseRevision);
        var input=new Adoption(taskId,proposalId,baseRevision);
        var session=session(connection);
        if (session==null) return receipt(Status.CONTEXT_MISSING,input,0);
        long now=clock.millis(); prune(session,now);
        var recorded=session.events.get(eventId);
        if (recorded!=null) return recorded.input().equals(input) ? recorded.receipt() : receipt(Status.EVENT_CONFLICT,input,0);
        var task=session.tasks.get(taskId);
        // BUSY means the event was not admitted. All admitted results, including rejections,
        // retain their fingerprint. Exact close is a separate priority operation below.
        if (session.events.size()>=maxEvents) return receipt(Status.BUSY,input,task==null?0:task.adopted.revision());
        if (task==null || task.closed) {
            var rejected=receipt(task==null?Status.CONTEXT_MISSING:Status.TASK_CLOSED,input,task==null?0:task.adopted.revision());
            session.events.put(eventId,new RecordedEvent(input,rejected,task==null?deadline(now,taskTtlMs):task.expiresAt));
            return rejected;
        }
        Receipt result;
        var committed=task.committed.get(proposalId);
        var pending=task.pending.get(proposalId);
        if (committed!=null) {
            result=baseRevision==committed.committedRevision()-1 ? committed : receipt(Status.STALE_REVISION,input,task.adopted.revision());
        } else if (pending==null) {
            result=receipt(Status.CONTEXT_MISSING,input,task.adopted.revision());
        } else if (pending.proposal().baseRevision()!=baseRevision || task.adopted.revision()!=baseRevision) {
            result=receipt(Status.STALE_REVISION,input,task.adopted.revision());
        } else if (now>=pending.expiresAt()) {
            result=receipt(Status.EXPIRED,input,task.adopted.revision());
        } else {
            task.adopted=pending.next();
            result=receipt(Status.ACCEPTED,input,task.adopted.revision());
            task.committed.put(proposalId,result);
            task.pending.remove(proposalId);
        }
        session.events.put(eventId,new RecordedEvent(input,result,task.expiresAt));
        return result;
    }

    public synchronized Optional<Snapshot> snapshot(Connection connection, String taskId) {
        identifier(taskId);
        var session=session(connection);
        if (session==null) return Optional.empty();
        prune(session,clock.millis());
        var task=session.tasks.get(taskId);
        return task==null || task.closed ? Optional.empty() : Optional.of(task.adopted);
    }

    /** Exact task closure bypasses pending/event capacity. It never targets the latest task implicitly. */
    public synchronized Status close(Connection connection, String taskId) {
        identifier(taskId);
        var session=session(connection);
        if (session==null) return Status.CONTEXT_MISSING;
        prune(session,clock.millis());
        var task=session.tasks.get(taskId);
        if (task==null) return Status.CONTEXT_MISSING;
        if (task.closed) return Status.TASK_CLOSED;
        task.closed=true; task.pending.clear();
        session.drafts.values().removeIf(p->p.pending().proposal().businessTaskId().equals(taskId));
        // Keep only identity/receipt tombstones until the original absolute task deadline.
        task.adopted=new Snapshot(task.adopted.revision(),Map.of(),null);
        if (taskId.equals(session.activeTask)) session.activeTask=null;
        return Status.ACCEPTED;
    }

    public synchronized void disconnect(Connection connection) {
        var session=session(connection);
        if (session!=null) sessions.remove(new OwnerSession(connection.owner(),connection.session()));
    }
    private Session session(Connection connection) {
        if (connection==null) return null;
        var session=sessions.get(new OwnerSession(connection.owner(),connection.session()));
        return session!=null && session.connection.equals(connection) ? session : null;
    }
    private void prune(Session session,long now) {
        session.tasks.values().removeIf(task->now>=task.expiresAt);
        session.events.values().removeIf(event->now>=event.expiresAt());
        session.drafts.values().removeIf(draft->now>=draft.pending().expiresAt());
        if (!session.tasks.containsKey(session.activeTask)) session.activeTask=null;
    }
    private static Prepared rejected(Status status) { return new Prepared(status,null); }
    private static Receipt receipt(Status status, Adoption input, long revision) {
        return new Receipt(status,input.taskId(),input.proposalId(),revision);
    }
    private static long deadline(long now,long ttl) {
        try { return Math.addExact(now,ttl); } catch (ArithmeticException e) { return Long.MAX_VALUE; }
    }
    private static void identifier(String value) {
        if (value==null || value.isBlank() || value.length()>128) throw new IllegalArgumentException("invalid business identity");
    }
    private static void revision(long revision) {
        if (revision<0 || revision==Long.MAX_VALUE) throw new IllegalArgumentException("invalid business revision");
    }
    private static Map<String,String> validateSlots(Map<String,String> slots) {
        if (slots==null || slots.size()>64) throw new IllegalArgumentException("invalid business snapshot size");
        int size=0;
        for (var slot:slots.entrySet()) {
            identifier(slot.getKey());
            if (slot.getValue()==null || slot.getValue().length()>2048) throw new IllegalArgumentException("invalid business slot");
            size+=slot.getKey().length()+slot.getValue().length();
        }
        if (size>32768) throw new IllegalArgumentException("business snapshot too large");
        return Map.copyOf(slots);
    }
}
