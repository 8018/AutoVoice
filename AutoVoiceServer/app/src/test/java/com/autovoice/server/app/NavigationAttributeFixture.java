package com.autovoice.server.app;

import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.contracts.*;
import com.autovoice.server.navigation.*;
import com.autovoice.server.navigationmodel.*;
import com.autovoice.server.navigation.NavigationAttributeVerifier.*;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Controlled evidence fixture for negotiated turns. */
class NavigationAttributeFixture {
    final AgentExecutionRuntime runtime=new AgentExecutionRuntime();
    final McpSkillRegistry registry=mock(McpSkillRegistry.class);
    final Query query=new Query("咖啡厅","北京","","咖啡厅","","",true);
    final Snapshot snapshot=snapshot();
    Snapshot prepared=snapshot;
    boolean supportsFailure;
    final CompletableFuture<Snapshot> current=new CompletableFuture<>();
    int reads;
    int revisions;
    final NavigationAttributeSource source=new NavigationAttributeSource() {
        public boolean supports(String text){if(supportsFailure)throw new IllegalStateException("controlled routing outage");return text!=null&&text.contains("营业");}
        public CompletableFuture<Snapshot> prepare(SessionContext c,String text){assertEquals("device",c.owner());return CompletableFuture.completedFuture(prepared);}
        public CompletableFuture<Snapshot> current(SessionContext c,Query q){assertEquals("device",c.owner());assertEquals(query,q);reads++;return current;}
        public CompletableFuture<Snapshot> revise(SessionContext c,Query original,String text){assertEquals(query,original);revisions++;return CompletableFuture.completedFuture(prepared);}
    };
    final SessionContext context=new SessionContext("public-attribute","zh-CN",Map.of(),"device","",1,1,Long.MAX_VALUE);
    void close(){runtime.close();}
    Snapshot snapshot() {
        var now=Instant.now();var places=new ArrayList<Place>();
        for(int n=1;n<=2;n++) {
            String id="public-"+n;
            var identity=new Evidence(id,"identity","",Truth.TRUE,Kind.OBSERVATION,"test-provider",now,now.plusSeconds(30),"v1","Asia/Shanghai",false);
            var open=new Evidence(id,"openNow","",Truth.TRUE,Kind.OBSERVATION,"test-provider",now,now.plusSeconds(30),"v1","Asia/Shanghai",false);
            places.add(new Place(id,"公开测试咖啡厅"+n,39.9087,116.3975+n*0.001,"GCJ02","咖啡厅","",identity,List.of(open)));
        }return new Snapshot(query,"v1",Set.of("test-provider"),places);
    }
}
