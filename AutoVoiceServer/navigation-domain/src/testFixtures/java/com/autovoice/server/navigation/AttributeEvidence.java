package com.autovoice.server.navigation;

import com.autovoice.server.navigation.NavigationAttributeVerifier.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** Shared, controlled evidence with no session, network or transport dependencies. */
class AttributeEvidence {
    final AtomicLong now=new AtomicLong(Instant.parse("2026-12-02T00:00:00Z").toEpochMilli());
    final Clock clock=new Clock(){public ZoneId getZone(){return ZoneOffset.UTC;} public Clock withZone(ZoneId z){return this;} public Instant instant(){return Instant.ofEpochMilli(now.get());}};
    final Query query=new Query("咖啡厅","北京","","咖啡厅","","",true);
    Snapshot initial=snapshot("v1",Truth.TRUE,false,116.3975);
    Evidence fact(String id,String field,Truth truth,boolean synthetic) {return new Evidence(id,field,"",truth,Kind.OBSERVATION,"controlled-test-provider",clock.instant(),clock.instant().plusSeconds(30),"source-v1","Asia/Shanghai",synthetic);}
    Snapshot snapshot(String version,Truth truth,boolean synthetic,double lon) {
        var places=new ArrayList<Place>();
        for(int index=1;index<=2;index++) {
            var id="public-poi-"+index;
            places.add(new Place(id,"公开咖啡测试点"+index,39.9087,lon+index*0.0001,"GCJ02","咖啡厅","",
                fact(id,"identity",Truth.TRUE,synthetic),List.of(fact(id,"openNow",truth,synthetic))));
        }
        return new Snapshot(query,version,Set.of("controlled-test-provider"),places);
    }
}
