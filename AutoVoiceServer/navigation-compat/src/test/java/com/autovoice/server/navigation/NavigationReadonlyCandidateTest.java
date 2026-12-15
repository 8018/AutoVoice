package com.autovoice.server.navigation;

import com.autovoice.server.contracts.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import static org.junit.jupiter.api.Assertions.*;

class NavigationReadonlyCandidateTest {
    private final SessionContext context=new SessionContext("readonly-test","zh-CN",Map.of());
    private Reply reply(String marker) {
        String json="[{\"poiname\":\"公开商场\",\"lat\":39.9,\"lon\":116.4,"+marker+"}]";
        return Reply.ofAction(Intent.of("1.0","navigation","choose_destination",Map.of("candidates",SlotValue.stringValue(json)),1,"navigation.resolve",null),"仅核验条件");
    }
    @Test void legacySelectionRejectsReadonlySyntheticAndUnrevalidatedEvidence() {
        for(String marker:List.of("\"readOnly\":true","\"synthetic\":true","\"attributeVerification\":{\"validUntil\":\"2020-01-01T00:00:00Z\"}")) {
            var source=reply(marker);
            var legacy=new NavigationDialogService();assertNull(legacy.prepare(context,source).intent(),marker);
        }
    }
    @Test void businessPolicyCannotConvertReadonlySyntheticOrExpiredEvidenceIntoLocalCommands() {
        for(String marker:List.of("\"readOnly\":true","\"synthetic\":true","\"attributeVerification\":{\"validUntil\":\"2020-01-01T00:00:00Z\"}")) {
            var source=reply(marker);
            var policy=new NavigationBusinessPolicy(json->CompletableFuture.completedFuture(source));
            var input=new BusinessDomainPolicy.Input(context,"导航到公开商场",Map.of(),null);
            var result=policy.prepare(input,(c,t)->{throw new AssertionError();}).join().orElseThrow();
            assertInstanceOf(DialogueProposal.Error.class,result.directive(),marker);
        }
    }
}
