package com.autovoice.server.navigation;

import com.autovoice.server.contracts.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class NavigationBusinessPolicyTest {
    final SessionContext context=new SessionContext("s","zh-CN",Map.of());
    BusinessDomainPolicy.Input input(String text,Map<String,String> slots,DialogueProposal.Directive previous){return new BusinessDomainPolicy.Input(context,text,slots,previous);}
    @Test void oneVerifiedOrdinaryPlaceExecutesWithoutSelection() {
        var policy = new NavigationBusinessPolicy(json -> CompletableFuture.completedFuture(
                NavigationCandidateReplies.fromResolution("""
                    {"destinations":[{"query":"市民中心","candidates":[{"poiname":"市民中心","lat":22.5,"lon":114}]}]}
                    """).orElseThrow()));
        var decision = policy.prepare(input("导航到市民中心",Map.of(),null),(c,t)->fail()).join().orElseThrow();
        assertInstanceOf(DialogueProposal.Execute.class,decision.directive());
    }
    @Test void missingDestinationAsksThenVerifiedSearchProducesCandidatesWithoutExecute() {
        var calls=new AtomicInteger();var policy=new NavigationBusinessPolicy(json->{calls.incrementAndGet();return CompletableFuture.completedFuture(candidates());});
        assertTrue(policy.accepts("帮我导航"));
        var ask=policy.prepare(input("帮我导航",Map.of(),null),(c,t)->{throw new AssertionError("no model needed");}).join().orElseThrow();
        assertInstanceOf(DialogueProposal.AskInfo.class,ask.directive());assertEquals(0,calls.get());
        var selected=policy.prepare(input("北京南站",ask.slots(),ask.directive()),(c,t)->{throw new AssertionError("one direct resolution only");}).join().orElseThrow();
        var select=assertInstanceOf(DialogueProposal.Select.class,selected.directive());assertEquals(2,select.candidates().size());assertEquals(1,calls.get());
        assertEquals(39.866,select.candidates().get(1).command().destination().latitude());
        assertEquals(DialogueProposal.CoordinateSystem.GCJ02,select.candidates().get(1).command().destination().coordinateSystem());
    }
    @Test void unsupportedExistingNavigationFeaturesStayOnLegacyPath() {
        var policy=new NavigationBusinessPolicy(json->{throw new AssertionError("must not search");});
        for(String text:List.of("先去北京南站然后去天安门","导航到北京南站，避开高速","去公司","查去天安门的路线要多久","找附近正在营业的充电站"))assertFalse(policy.accepts(text),text);
    }
    @Test void activityClausesKeepFullOriginalInputOnLegacyPlannerWithoutPoiLookup() {
        var calls=new AtomicInteger();var policy=new NavigationBusinessPolicy(json->{calls.incrementAndGet();return CompletableFuture.completedFuture(candidates());});
        for(String text:List.of("去爱情广场买杯咖啡","导航到北京南站接人","去爱情广场吃饭","去爱情广场喝咖啡","去北京南站办事","去爱情广场买东西")) {
            assertFalse(policy.accepts(text),text);
            assertTrue(policy.prepare(input(text,Map.of(),null),(c,t)->{throw new AssertionError("policy should delegate rather than invoke legacy itself");}).join().isEmpty(),text);
        }
        assertEquals(0,calls.get());assertTrue(policy.accepts("去爱情广场"));
    }
    @Test void malformedAndFailedResolutionNeverProducesExecutableCoordinates() {
        for(Reply reply:List.of(Reply.ofAction(Intent.of("1.0","navigation","navigate",Map.of("latitude",SlotValue.number(39.9)),1,"model",null),"直接导航"),Reply.ofText("未找到可靠地点"))) {
            var policy=new NavigationBusinessPolicy(json->CompletableFuture.completedFuture(reply));
            var result=policy.prepare(input("导航到北京南站",Map.of(),null),(c,t)->{throw new AssertionError();}).join().orElseThrow();
            assertInstanceOf(DialogueProposal.Error.class,result.directive());
        }
        var policy=new NavigationBusinessPolicy(json->CompletableFuture.failedFuture(new TimeoutException()));
        assertInstanceOf(DialogueProposal.Error.class,policy.prepare(input("导航到北京南站",Map.of(),null),(c,t)->{throw new AssertionError();}).join().orElseThrow().directive());
    }
    static Reply candidates(){return Reply.ofAction(Intent.of("1.0","navigation","choose_destination",Map.of("candidates",SlotValue.stringValue("[{\"poiname\":\"北京南站\",\"lat\":39.865,\"lon\":116.378,\"coordinateSystem\":\"GCJ02\"},{\"poiname\":\"北京南站东门\",\"lat\":39.866,\"lon\":116.379,\"coordinateSystem\":\"GCJ02\"}]")),1,"navigation.resolve",null),"请选择地点");}
}
