package com.autovoice.server.navigationmodel;

import com.autovoice.server.navigation.*;

import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.navigation.ChargingPlanningKernel.*;
import java.util.concurrent.CompletableFuture;

/** Authenticated server-installed source only. No model/web/facade payload can implement authority.
 * Implementations must prepare all user conditions and bind vehicle/route reads to the supplied owner/session. */
public interface NavigationChargingSource {
    record Prepared(Request request,Snapshot snapshot) {}
    boolean supports(String transcript);
    CompletableFuture<Prepared> prepare(SessionContext context,String transcript);
    CompletableFuture<Prepared> current(SessionContext context,Request original);
    /** Reconcile a follow-up with the original full conditions; absence never permits ordinary-search fallback. */
    default CompletableFuture<Prepared> revise(SessionContext context,Request original,String transcript){return CompletableFuture.completedFuture(null);}
    NavigationChargingSource UNAVAILABLE=new NavigationChargingSource() {
        public boolean supports(String text){return false;}
        public CompletableFuture<Prepared> prepare(SessionContext c,String t){return CompletableFuture.completedFuture(null);}
        public CompletableFuture<Prepared> current(SessionContext c,Request r){return CompletableFuture.completedFuture(null);}
    };
}
