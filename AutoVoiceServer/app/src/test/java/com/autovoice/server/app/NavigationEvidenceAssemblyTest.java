package com.autovoice.server.app;

import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.server.skillmcp.RegistrySnapshot;
import com.autovoice.server.navigation.EvidenceVerifier.Result;
import com.autovoice.server.navigationmodel.NavigationAttributeSource;
import com.autovoice.server.navigationmodel.NavigationChargingSource;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NavigationEvidenceAssemblyTest {
    @Test void negotiatedTurnRevalidatesOnlyTheOriginalSessionWithoutAModelOrLegacyCommand() {
        var f = new NavigationAttributeFixture();
        try {
            org.mockito.Mockito.when(f.registry.currentSnapshot()).thenReturn(RegistrySnapshot.empty());
            var config = new BusinessBackendConfig();
            var service = config.navigationTurns(new org.springframework.mock.env.MockEnvironment()
                            .withProperty("autovoice.navigation.proposal-enabled","true"),
                    f.registry, f.runtime, Clock.systemUTC(), f.source,
                    NavigationChargingSource.UNAVAILABLE, config.navigationVerifier());
            var session = f.context.sessionId();
            var connection = new NavigationTurns.Connection(session, "link", service);
            var context = f.context.withAttr(NavigationTurns.CONNECTION, connection)
                    .withAttr(NavigationTurns.INPUT, new NavigationTurns.Input("t1", null, null));
            var reply = service.complete(context, "去现在营业的咖啡厅", "turn", null).join();
            assertNull(reply.intent());
            assertNull(reply.dialogue());
            var proposal = reply.navigation();
            assertNotNull(proposal);
            var candidates = (List<?>) proposal.stops().getFirst().get("candidates");
            var choice = (Map<?,?>) candidates.getLast();
            Map<String,Object> request = Map.of("sessionId",session,"queryRef",proposal.queryRef(),
                    "operationId","op","action","REVALIDATE","stopIds",List.of("s1"),
                    "candidateIds",List.of(choice.get("id")),"evidenceRefs",List.of(choice.get("evidenceRef")),
                    "navigationContext", Map.of("turnId","t2","base",
                            Map.of("taskId","task1","revision",2,"interactionId","i1"),"expectationId","e1"));
            var other = new NavigationTurns.Connection(session, "reconnected", service);
            assertEquals("EXPIRED",service.query(other,request).join().get("status"));
            assertEquals(0, f.reads);
            f.current.complete(f.snapshot);
            var validated = service.query(connection, request).join();
            assertEquals("VALID",validated.get("status"));
            assertEquals(request.get("evidenceRefs"),validated.get("evidenceRefs"));
            assertEquals(1, f.reads);
        } finally { f.close(); }
    }

    @Test void aFreshObservationIsRequiredForTheSelectedCandidate() {
        var fixture = new NavigationAttributeFixture();
        try {
            var authority = new NavigationEvidenceService(fixture.source, NavigationChargingSource.UNAVAILABLE, Clock.systemUTC());
            var offer = authority.prepare(fixture.context, "去现在营业的咖啡厅").join();
            var options = offer.resolution().stops().getFirst().result().places();
            assertEquals(2, options.size());
            assertEquals(Result.CHANGED, offer.review().check(List.of("unrelated")));
            assertEquals(0,fixture.reads);
            fixture.current.complete(fixture.snapshot);
            assertEquals(Result.VALID, offer.review().check(List.of(options.getLast().evidenceRef())));
            assertEquals(1,fixture.reads);
            var guest = new SessionContext("guest","zh-CN",Map.of());
            assertNull(authority.prepare(guest,"去现在营业的咖啡厅").join());
        } finally { fixture.close(); }
    }

    @Test void chargingRecheckMatchesTheWholeItineraryAndRejectsUnverifiedSubstitution() {
        var fixture = new NavigationChargingFixture();
        try {
            var authority = new NavigationEvidenceService(NavigationAttributeSource.UNAVAILABLE,fixture.source, Clock.systemUTC());
            var offer = authority.prepare(fixture.context, "去北京南站先充电，到达至少20%").join();
            var stops = offer.resolution().stops();
            assertEquals(2,stops.size());
            var evidence = stops.stream().map(s -> s.result().places().getFirst().evidenceRef()).toList();
            assertEquals(Result.CHANGED,offer.review().check(evidence.reversed()));
            assertEquals(Result.CHANGED,offer.review().check(evidence.subList(0,1)));
            assertEquals(0,fixture.reads);
            fixture.current.complete(fixture.original);
            assertEquals(Result.VALID,offer.review().check(evidence));
            assertEquals(1,fixture.reads);
        } finally { fixture.close(); }
    }
}
