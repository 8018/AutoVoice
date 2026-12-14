package com.autovoice.server.navigationcap;

import com.autovoice.server.navigation.NavigationAttributeVerifier;
import com.autovoice.server.navigation.NavigationAttributeVerifier.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;

/** Read-only until an authenticated source and selection-time revalidation protocol are installed. */
final class NavigationAttributePlanner {
    private static final ObjectMapper JSON=new ObjectMapper();
    static String resolve(JsonNode args,List<NavigationPlaceConstraintService.Constraints> conditions,AttributeInputProvider provider) {
        if (conditions.size()!=1) return null; // Existing unsupported response for multi-stop conditions.
        var c=conditions.get(0);
        var query=new Query(args.path("destinations").get(0).asText().strip(),args.path("city").asText(""),c.brand(),c.category(),c.alias(),c.feature(),c.openNow());
        try {
            var snapshot=provider.current().apply(query);
            if(snapshot==null)return null;
            var fields=args.fieldNames();
            while(fields.hasNext())if(!Set.of("destinations","city","constraints").contains(fields.next()))
                return blocked("属性核验尚不能验证附加的距离或路线条件，请明确调整条件后重试。");
            if (!query.equals(snapshot.query()) || snapshot.version()==null || snapshot.version().isBlank())
                return blocked("地点或条件已经变化，请重新核验。");
            var assessments=NavigationAttributeVerifier.assess(query,snapshot,provider.clock().instant());
            if(!snapshot.equals(provider.current().apply(query)))return blocked("属性来源版本已变化，请重新核验。");
            var now=provider.clock().instant();
            if(assessments.stream().anyMatch(a->a.truth()==Truth.TRUE && (a.validUntil()==null || a.validUntil().isBefore(now))))
                return blocked("属性证据已过期，请重新核验。");
            var out=JSON.createObjectNode().put("readOnly",true).put("executable",false).put("attributeVersion",snapshot.version());
            var all=out.putArray("attributeAssessments");var candidates=out.putArray("attributeCandidates");
            var names=new ArrayList<String>();boolean synthetic=false;
            for(var assessment:assessments) {
                var p=assessment.place();var row=all.addObject().put("poiId",p.id()).put("truth",assessment.truth().name());
                var reasons=row.putArray("conditions");
                for(var condition:assessment.conditions())reasons.addObject().put("field",condition.field()).put("truth",condition.truth().name()).put("reason",condition.reason());
                if(assessment.truth()!=Truth.TRUE)continue;
                var item=candidates.addObject().put("poiId",p.id()).put("poiname",p.name()).put("lat",p.latitude()).put("lon",p.longitude())
                    .put("coordinateSystem",p.coordinateSystem()).put("truth","TRUE").put("readOnly",true).put("synthetic",assessment.synthetic())
                    .put("validUntil",assessment.validUntil().toString());
                item.putObject("attributeVerification").put("version",snapshot.version()).put("validUntil",assessment.validUntil().toString());
                var evidence=item.putArray("evidence");
                for(var fact:assessment.conditions().stream().flatMap(condition->condition.evidence().stream()).distinct().toList())
                    evidence.addObject().put("poiId",fact.poiId()).put("field",fact.field()).put("condition",fact.condition())
                        .put("truth",fact.truth().name()).put("source",fact.source()).put("sourceVersion",fact.sourceVersion())
                        .put("observedAt",fact.observedAt().toString()).put("validUntil",fact.validUntil().toString()).put("synthetic",fact.synthetic());
                names.add(p.name());synthetic|=assessment.synthetic();
            }
            if(names.isEmpty())out.put("blocked",true).put("message","没有地点通过全部条件核验；不满足与无法核验已分别记录，请明确是否调整条件。");
            else out.put("message",(synthetic?"以下为合成测试证据，不能用于真实导航。":"")+"只读核验结果："+String.join("、",names)+
                "。当前尚未接通选择时重新核验，不能据此启动导航。");
            return out.toString();
        } catch(RuntimeException unavailable) { return blocked("地点属性来源暂时不可用，不能核验这些条件。"); }
    }
    private static String blocked(String message) {return JSON.createObjectNode().put("blocked",true).put("readOnly",true).put("executable",false).put("message",message).toString();}
}
