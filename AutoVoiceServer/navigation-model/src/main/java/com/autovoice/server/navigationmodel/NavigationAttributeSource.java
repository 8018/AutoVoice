package com.autovoice.server.navigationmodel;

import com.autovoice.server.navigation.*;

import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.navigation.NavigationAttributeVerifier.*;
import java.util.concurrent.CompletableFuture;

/** Internal authenticated provider/preparation boundary. Model fields and web snippets are not authority.
 * Implementations must bind all reads to the supplied authenticated device/session and retain the
 * user's complete conditions in Snapshot.query. No production adapter is available by default. */
public interface NavigationAttributeSource {
    boolean supports(String transcript);
    CompletableFuture<Snapshot> prepare(SessionContext context,String transcript);
    CompletableFuture<Snapshot> current(SessionContext context,Query query);
    /** Interpret a follow-up against all original conditions; unsupported revisions must not lose them. */
    default CompletableFuture<Snapshot> revise(SessionContext context,Query original,String transcript){return CompletableFuture.completedFuture(null);}
    NavigationAttributeSource UNAVAILABLE=new NavigationAttributeSource() {
        public boolean supports(String transcript){return false;}
        public CompletableFuture<Snapshot> prepare(SessionContext context,String transcript){return CompletableFuture.completedFuture(null);}
        public CompletableFuture<Snapshot> current(SessionContext context,Query query){return CompletableFuture.completedFuture(null);}
    };
}
