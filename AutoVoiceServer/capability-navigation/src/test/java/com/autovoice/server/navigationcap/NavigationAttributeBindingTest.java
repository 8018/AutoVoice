package com.autovoice.server.navigationcap;

import com.autovoice.server.navigation.NavigationAttributeVerifier.*;
import com.autovoice.server.navigation.NavigationCandidateReplies;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class NavigationAttributeBindingTest {
    static final ObjectMapper JSON=new ObjectMapper();
    static final Instant NOW=Instant.parse("2026-12-01T08:30:00Z");
    static final Query QUERY=new Query("公开商场","北京","","商场","","有摩天轮",true);
    static Evidence proof(String field,String condition,Truth truth) { return new Evidence("poi1",field,condition,truth,Kind.OBSERVATION,
        "synthetic-provider",NOW.minusSeconds(1),NOW,"source-v1",null,true); }
    static Place place(List<Evidence> facts) { return new Place("poi1","公开商场",39.9,116.4,"GCJ02","购物服务;商场","公开别名",proof("identity","",Truth.TRUE),facts); }
    static Snapshot snapshot() { return new Snapshot(QUERY,"snapshot-v1",Set.of("synthetic-provider"),List.of(place(List.of(
        proof("feature","有摩天轮",Truth.TRUE),proof("openNow","",Truth.TRUE))))); }
    static Snapshot withFacts(List<Evidence> facts) { return new Snapshot(QUERY,"snapshot-v1",Set.of("synthetic-provider"),List.of(place(facts))); }
    static String args(Query q) { var args=JSON.createObjectNode();args.putArray("destinations").add(q.destination());args.put("city",q.city());
        var c=args.putArray("constraints").addObject();
        if(!q.brand().isBlank())c.put("brand",q.brand());if(!q.category().isBlank())c.put("category",q.category());
        if(!q.alias().isBlank())c.put("alias",q.alias());if(!q.feature().isBlank())c.put("feature",q.feature());if(q.openNow())c.put("openNow",true);
        return args.toString(); }
    static JsonNode resolve(AttributeInputProvider provider,Query query) throws Exception {
        var facade=new NavigationToolFacade(Map.of(),(name,input)->{throw new AssertionError("No speculative paid map lookup");},provider);
        return JSON.readTree(facade.resolve(args(query)));
    }
    static JsonNode resolve(Snapshot snapshot) throws Exception { return resolve(new AttributeInputProvider(query->snapshot,Clock.fixed(NOW,ZoneOffset.UTC)),QUERY); }
    static JsonNode normal(JsonNode result) { assertFalse(result.path("blocked").asBoolean(),result.toString());
        assertTrue(result.path("readOnly").asBoolean());assertFalse(result.path("executable").asBoolean());
        assertEquals(1,result.path("attributeCandidates").size(),result.toString());return result.path("attributeCandidates").get(0); }
    static void unknown(JsonNode result) { assertTrue(result.path("blocked").asBoolean(),result.toString());assertTrue(result.path("attributeCandidates").isEmpty()); }
    static Evidence copy(Evidence e,String poi,String source,Instant observed,Instant until,Truth truth,Kind kind) {
        return new Evidence(poi,e.field(),e.condition(),truth,kind,source,observed,until,e.sourceVersion(),e.zoneId(),true); }

    @Test void validSamePoiFacilityOpeningAndCategoryProduceExplainedReadonlyCandidate() throws Exception {
        var result=resolve(snapshot());var c=normal(result);assertEquals("poi1",c.path("poiId").asText());assertTrue(c.path("synthetic").asBoolean());
        assertEquals("TRUE",c.path("truth").asText());assertTrue(c.path("evidence").size()>=3);assertEquals(NOW.toString(),c.path("validUntil").asText());
        var reply=NavigationCandidateReplies.fromResolution(result.toString()).orElseThrow();assertNull(reply.intent());
        assertTrue(reply.text().contains("公开商场"));assertTrue(reply.text().contains("只读"));
    }
    @Test void falseAndUnknownRemainDistinctAndNoStrictConditionIsDropped() throws Exception {
        var denied=resolve(withFacts(List.of(proof("feature","有摩天轮",Truth.FALSE),proof("openNow","",Truth.TRUE))));unknown(denied);
        assertEquals("FALSE",denied.path("attributeAssessments").get(0).path("truth").asText());
        var missing=resolve(withFacts(List.of(proof("openNow","",Truth.TRUE))));unknown(missing);
        assertEquals("UNKNOWN",missing.path("attributeAssessments").get(0).path("truth").asText());
    }
    @Test void aliasOrAnotherBranchCannotProveRequestedFacility() throws Exception {
        var f=proof("feature","有摩天轮",Truth.TRUE);
        unknown(resolve(withFacts(List.of(copy(f,"other-branch",f.source(),f.observedAt(),f.validUntil(),f.truth(),f.kind()),proof("openNow","",Truth.TRUE)))));
        unknown(resolve(withFacts(List.of(proof("alias","有摩天轮",Truth.TRUE),proof("openNow","",Truth.TRUE)))));
    }
    @Test void expiryFutureUntrustedMissingSourceAndSchedulesStayUnknown() throws Exception {
        var f=proof("feature","有摩天轮",Truth.TRUE);
        for(var bad:List.of(copy(f,f.poiId(),f.source(),f.observedAt(),NOW.minusNanos(1),f.truth(),f.kind()),
            copy(f,f.poiId(),f.source(),NOW.plusNanos(1),NOW.plusSeconds(10),f.truth(),f.kind()),
            copy(f,f.poiId(),"model",f.observedAt(),f.validUntil(),f.truth(),f.kind()),
            copy(f,f.poiId(),null,f.observedAt(),f.validUntil(),f.truth(),f.kind()),
            copy(f,f.poiId(),f.source(),f.observedAt(),f.validUntil(),f.truth(),Kind.SCHEDULE)))
            unknown(resolve(withFacts(List.of(bad,proof("openNow","",Truth.TRUE)))));
        var open=proof("openNow","",Truth.TRUE);
        unknown(resolve(withFacts(List.of(f,copy(open,open.poiId(),open.source(),open.observedAt(),open.validUntil(),open.truth(),Kind.SCHEDULE)))));
    }
    @Test void conflictingCurrentObservationsAreUnknownInsteadOfFirstWins() throws Exception {
        var result=resolve(withFacts(List.of(proof("feature","有摩天轮",Truth.TRUE),proof("feature","有摩天轮",Truth.FALSE),proof("openNow","",Truth.TRUE))));
        unknown(result);assertEquals("UNKNOWN",result.path("attributeAssessments").get(0).path("truth").asText());
    }
    @Test void snapshotForOldCityOrConditionsCannotSatisfyNewQuery() throws Exception {
        var changed=new Query(QUERY.destination(),"上海",QUERY.brand(),QUERY.category(),QUERY.alias(),QUERY.feature(),QUERY.openNow());
        unknown(resolve(new AttributeInputProvider(q->snapshot(),Clock.fixed(NOW,ZoneOffset.UTC)),changed));
        var changedFeature=new Query(QUERY.destination(),QUERY.city(),"",QUERY.category(),"","儿童设施",true);
        unknown(resolve(new AttributeInputProvider(q->snapshot(),Clock.fixed(NOW,ZoneOffset.UTC)),changedFeature));
    }
    @Test void providerRevisionChangeDuringFilteringDiscardsOldCandidates() throws Exception {
        var n=new AtomicInteger();var s=snapshot();var changed=new Snapshot(s.query(),"snapshot-v2",s.allowedSources(),s.places());
        unknown(resolve(new AttributeInputProvider(q->n.getAndIncrement()==0?s:changed,Clock.fixed(NOW,ZoneOffset.UTC)),QUERY));
        assertTrue(n.get()>=2);
    }
    @Test void unavailableAndFailedProviderNeverFallBackToUnverifiedMapSummary() throws Exception {
        unknown(resolve((Snapshot)null));unknown(resolve(new AttributeInputProvider(q->{throw new IllegalStateException("source unavailable");},Clock.fixed(NOW,ZoneOffset.UTC)),QUERY));
    }
    @Test void unknownOrFalseIdentityCannotAuthorizeOtherTrueAttributes() throws Exception {
        var s=snapshot();var p=s.places().get(0);var i=p.identity();
        var wrong=new Place(p.id(),p.name(),p.latitude(),p.longitude(),p.coordinateSystem(),p.category(),p.alias(),
            copy(i,"wrong",i.source(),i.observedAt(),i.validUntil(),Truth.TRUE,i.kind()),p.attributes());
        unknown(resolve(new Snapshot(s.query(),s.version(),s.allowedSources(),List.of(wrong))));
    }
    @Test void brandAndCategoryAreConjunctiveWithDynamicConditions() throws Exception {
        for(String brand:List.of("公开","不存在品牌")) {
            var q=new Query(QUERY.destination(),QUERY.city(),brand,QUERY.category(),"",QUERY.feature(),true);
            var s=snapshot();var result=resolve(new AttributeInputProvider(ignored->new Snapshot(q,s.version(),s.allowedSources(),s.places()),Clock.fixed(NOW,ZoneOffset.UTC)),q);
            if(brand.equals("公开"))normal(result);else {unknown(result);assertEquals("FALSE",result.path("attributeAssessments").get(0).path("truth").asText());}
        }
    }
    @Test void malformedIdentityDoesNotHideAnIndependentVerifiedCandidate() throws Exception {
        var s=snapshot();var p=s.places().get(0);var malformed=new Place(null,"坏数据",Double.NaN,116.4,"GCJ02","商场","",null,List.of());
        var result=resolve(new Snapshot(s.query(),s.version(),s.allowedSources(),List.of(malformed,p)));
        normal(result);assertEquals("UNKNOWN",result.path("attributeAssessments").get(0).path("truth").asText());
    }
    @Test void duplicatePoiIdentityIsNotResolvedByPickingTheFirstRow() throws Exception {
        var s=snapshot();unknown(resolve(new Snapshot(s.query(),s.version(),s.allowedSources(),List.of(s.places().get(0),s.places().get(0)))));
    }
    @Test void unknownEvidenceExplainsExpiredAndUninterpretedScheduleReasons() throws Exception {
        var f=proof("feature","有摩天轮",Truth.TRUE);
        for(var bad:List.of(copy(f,f.poiId(),f.source(),f.observedAt(),NOW.minusNanos(1),f.truth(),f.kind()),
            copy(f,f.poiId(),f.source(),f.observedAt(),f.validUntil(),f.truth(),Kind.SCHEDULE))) {
            var result=resolve(withFacts(List.of(bad,proof("openNow","",Truth.TRUE))));unknown(result);
            String expected=bad.kind()==Kind.SCHEDULE?"schedule_semantics_unverified":"expired_observation";
            assertTrue(result.path("attributeAssessments").get(0).path("conditions").toString().contains(expected),result.toString());
        }
    }
    @Test void absentCategoryOrAliasIsUnknownRatherThanVerifiedFalse() throws Exception {
        var original=snapshot();var p=original.places().get(0);
        for(String field:List.of("category","alias"))for(String missing:Arrays.asList(null,"")) {
            var query=new Query(QUERY.destination(),QUERY.city(),"",field.equals("category")?"商场":"",field.equals("alias")?"公开别名":"",QUERY.feature(),true);
            var place=new Place(p.id(),p.name(),p.latitude(),p.longitude(),p.coordinateSystem(),field.equals("category")?missing:p.category(),
                field.equals("alias")?missing:p.alias(),p.identity(),p.attributes());
            var result=resolve(new AttributeInputProvider(q->new Snapshot(query,original.version(),original.allowedSources(),List.of(place)),Clock.fixed(NOW,ZoneOffset.UTC)),query);
            unknown(result);assertEquals("UNKNOWN",result.path("attributeAssessments").get(0).path("truth").asText(),field);
        }
    }
}
