package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.agentloop.ReadTurn.Call;
import com.autovoice.server.agentloop.ReadTurn.Outcome;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.agentloop.ReadTurn.FailureKind;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.autovoice.server.agentloop.ReadTurn.Next.*;
import static com.autovoice.server.skillmcp.ReadEvidenceTest.*;
import static org.junit.jupiter.api.Assertions.*;

class VerifiedReadTurnTest {
    private static final Questions SINGLE = new Questions(-1,false,1,List.of("杭州"),false,null);
    private static final Questions DOUBLE = new Questions(0,false,1,List.of("杭州"),false,null);
    private static final Questions IF = new Questions(1,true,1,List.of("杭州"),false,DayOfWeek.WEDNESDAY);
    private static final Call RAIN = new Call("w",W,CITY);
    private static final Call TODAY = new Call("d",D,"{}");
    private static final Call TOMORROW = new Call("d",D,"{\"offsetDays\":1}");
    private static final String TODAY_BODY = DATE.replace("16","15").replace("三","二").replace(":1}",":0}");

    private static FunctionTool tool(String name) {
        return new FunctionTool(name, "", "{}", new ToolExecutionTraits(true,true,false,false));
    }

    private static VerifiedReadTurn turn(Questions q) {
        return new VerifiedReadTurn(q, List.of(tool(D),tool(W)), F0, false, name -> true);
    }

    private static List<String> visible(VerifiedReadTurn turn) {
        return turn.visibleTools().stream().map(FunctionTool::name).toList();
    }

    @Test void twoReadsOneReply() {
        var t = turn(DOUBLE);
        assertEquals(List.of(D,W), visible(t));
        assertTrue(t.check(List.of(TODAY,RAIN)).allowed());
        assertTrue(t.permits(W,CITY));
        assertTrue(t.permits(D,"{\"offsetDays\":0,\"timezone\":\"Asia/Shanghai\"}"));
        assertFalse(t.permits(D,TOMORROW.boundArgs()));
        var done = t.observe(List.of(new Outcome(TODAY,TODAY_BODY,null), new Outcome(RAIN,FORECAST,null)));
        assertEquals(FINISH,done.next());
        assertTrue(done.answer().contains("12月15日") && done.answer().contains("杭州明天小雨"));
        assertTrue(visible(t).isEmpty());
        assertFalse(t.permits(W,CITY));
    }

    @Test void onlyMissingSkillRemainsVisible() {
        var t = turn(DOUBLE);
        assertTrue(t.check(List.of(TODAY)).allowed());
        assertEquals(CONTINUE,t.observe(List.of(new Outcome(TODAY,TODAY_BODY,null))).next());
        assertEquals(List.of(W),visible(t));
        assertEquals(CORRECT,t.reviewAnswer().next());
        assertFalse(t.check(List.of(new Call("again",D,"{\"offsetDays\":0}"))).allowed());
        assertTrue(t.check(List.of(RAIN)).allowed());
        assertEquals(FINISH,t.observe(List.of(new Outcome(RAIN,FORECAST,null))).next());
        assertTrue(t.answer().contains("小雨"));
    }

    @Test void partialFailurePreservesDate() {
        var t = turn(DOUBLE);
        assertTrue(t.check(List.of(RAIN)).allowed());
        var next = t.observe(List.of(new Outcome(RAIN,"SECRET_BODY",FailureKind.UNKNOWN)));
        assertEquals(CONTINUE,next.next());
        assertFalse(next.feedback().contains("SECRET_BODY"));
        assertEquals(List.of(D),visible(t));
        assertTrue(t.check(List.of(TODAY)).allowed());
        var done = t.observe(List.of(new Outcome(TODAY,TODAY_BODY,null)));
        assertEquals(FINISH,done.next());
        assertTrue(done.answer().contains("15") && done.answer().contains("没查到"));
        assertFalse(done.answer().contains("SECRET_BODY"));
    }

    @Test void noCityDoesNotOpenWeatherOrCarryFactsAcrossTurns() {
        var single = turn(new Questions(-1,false,1,List.of(),false,null));
        assertTrue(visible(single).isEmpty());
        assertEquals(FINISH,single.reviewAnswer().next());
        assertTrue(single.answer().contains("城市"));
        assertFalse(single.check(List.of(RAIN)).allowed());
        var both = turn(new Questions(0,false,1,List.of(),false,null));
        assertEquals(List.of(D),visible(both));
        assertTrue(both.check(List.of(TODAY)).allowed());
        var done = both.observe(List.of(new Outcome(TODAY,TODAY_BODY,null)));
        assertEquals(FINISH,done.next());
        assertTrue(done.answer().contains("15") && done.answer().contains("城市"));
        var fresh = turn(SINGLE);
        assertEquals(List.of(W),visible(fresh));
        assertFalse(fresh.answer().contains("15"));
    }

    @Test void prematureBatchExecutesNothing() {
        var t = turn(IF);
        assertEquals(List.of(D),visible(t));
        assertFalse(t.check(List.of(TOMORROW,RAIN)).allowed());
        assertFalse(t.permits(D,TOMORROW.boundArgs()));
        assertFalse(t.permits(W,CITY));
        assertFalse(t.check(List.of(new Call("again",W,CITY))).allowed());
        assertFalse(t.answer().contains("小雨"));
    }

    @Test void wednesdayOnlyAfterVerifiedDate() {
        var wAllowed = new AtomicBoolean(true);
        var t = new VerifiedReadTurn(IF,List.of(tool(D),tool(W)),F0,false,
                name -> !W.equals(name) || wAllowed.get());
        assertEquals(List.of(D),visible(t));
        assertTrue(t.check(List.of(TOMORROW)).allowed());
        assertFalse(t.permits(W,CITY));
        assertEquals(CONTINUE,t.observe(List.of(new Outcome(TOMORROW,DATE,null))).next());
        assertEquals(List.of(W),visible(t));
        assertTrue(t.check(List.of(RAIN)).allowed());
        assertTrue(t.permits(W,CITY));
        wAllowed.set(false);
        assertFalse(t.permits(W,CITY));
        assertTrue(visible(t).isEmpty());
        assertTrue(t.answer().contains("周三") && !t.answer().contains("小雨"));
    }

    @Test void falseAndUnknownBothSkipWeather() {
        for (boolean unknown : List.of(false,true)) {
            var t = new VerifiedReadTurn(IF,List.of(tool(D),tool(W)),
                    unknown ? F0 : F0.plusSeconds(86400), false, name -> true);
            assertTrue(t.check(List.of(TOMORROW)).allowed());
            var done = t.observe(List.of(new Outcome(TOMORROW,DATE.replace("16","17").replace("三","四"),null)));
            assertEquals(FINISH,done.next());
            assertEquals(unknown,done.answer().contains("未能核实"));
            assertEquals(!unknown,done.answer().contains("周四"));
            assertTrue(visible(t).isEmpty());
            assertFalse(t.check(List.of(RAIN)).allowed());
        }
    }

    @Test void oneExplicitTransientRetryOnly() {
        for (boolean recover : List.of(false,true)) {
            var t = turn(SINGLE);
            assertTrue(t.check(List.of(RAIN)).allowed());
            assertEquals(RETRY,t.observe(List.of(new Outcome(RAIN,"SECRET",FailureKind.TRANSIENT))).next());
            assertEquals(List.of(W),visible(t));
            var retry = new Call("w2",W,"{ \"city\" : \"杭州\" }");
            assertTrue(t.check(List.of(retry)).allowed());
            var done = t.observe(List.of(new Outcome(retry,recover ? FORECAST : "SECRET",
                    recover ? null : FailureKind.TRANSIENT)));
            assertEquals(FINISH,done.next());
            assertEquals(recover,done.answer().contains("小雨"));
            assertFalse(done.answer().contains("SECRET"));
            assertFalse(t.check(List.of(new Call("w3",W,CITY))).allowed());
        }
    }

    @Test void nonRetryableFailuresAndMissingDataCannotBeFetchedAgain() {
        for (FailureKind error : new FailureKind[]{FailureKind.UNKNOWN, FailureKind.INVALID_ARGUMENT,
                FailureKind.DENIED, null}) {
            var t = turn(SINGLE);
            assertTrue(t.check(List.of(RAIN)).allowed());
            var done = t.observe(List.of(new Outcome(RAIN,FORECAST.replace("16","15"),error)));
            assertEquals(FINISH,done.next());
            assertTrue(done.answer().contains("没查到"));
            assertFalse(t.check(List.of(new Call("w2",W,CITY))).allowed());
        }
    }

    @Test void rejectWrongCityDuplicateTargetDuplicateIdAndThirdCallBeforeDispatch() {
        var t = turn(DOUBLE);
        assertFalse(t.check(List.of(new Call("wrong",W,CITY.replace("杭州","苏州")))).allowed());
        assertFalse(t.check(List.of(new Call("a",D,"{}"),new Call("b",D,"{\"offsetDays\":0}"))).allowed());
        assertFalse(t.check(List.of(new Call("z",D,"{}"),new Call("z",W,CITY))).allowed());
        assertFalse(t.check(List.of(new Call("",D,"{}"))).allowed());
        assertFalse(t.check(List.of(TODAY,RAIN,new Call("third","car_control","{}"))).allowed());
        assertFalse(t.permits(D,"{}"));
        assertFalse(t.permits(W,CITY));
        assertTrue(t.check(List.of(new Call("correct",W,CITY))).allowed());
    }

    @Test void sameDayHighComparisonRequiresTwoMatchingMetrics() {
        var q = new Questions(-1,false,1,List.of("苏州","杭州"),true,null);
        var suzhou = new Call("s",W,CITY.replace("杭州","苏州"));
        String hangzhou = FORECAST.replace("\"condition\":\"小雨\"","\"high\":18,\"unit\":\"℃\"");
        String complete = hangzhou.replace("杭州","苏州").replace("18","16");
        for (String body : List.of(complete,complete.replace("high","current"),complete.replace("℃","?"),
                complete.replace("12-16","12-15"))) {
            var t = turn(q);
            assertEquals(List.of(W),visible(t));
            assertTrue(t.check(List.of(suzhou,RAIN)).allowed());
            var done = t.observe(List.of(new Outcome(suzhou,body,null),new Outcome(RAIN,hangzhou,null)));
            assertEquals(FINISH,done.next());
            assertTrue(done.answer().contains("杭州明天最高温18℃"));
            assertEquals(body.equals(complete),done.answer().contains("杭州高2℃"));
            assertEquals(!body.equals(complete),done.answer().contains("没查到"));
        }
    }

    @Test void observationDoesNotRequirePreflightOrIssueRetry() {
        var t = new VerifiedReadTurn(SINGLE,List.of(tool(W)),F0,true,name -> true);
        assertTrue(t.observeOnly());
        var done = t.observe(List.of(new Outcome(RAIN,"SECRET",FailureKind.TRANSIENT)));
        assertEquals(FINISH,done.next());
        assertFalse(done.feedback().contains("SECRET"));
    }
}
