package com.autovoice.server.gateway;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
class DialogueWireCodecTest {
 static final ObjectMapper JSON = new ObjectMapper();
 static final String PROPOSAL = "{\"businessTaskId\":\"task-1\",\"baseRevision\":0,\"nextRevision\":1,\"proposalId\":\"p-1\",\"expectationId\":\"e-1\",\"domain\":\"navigation\",\"expiresAtMs\":1800000000000,\"directive\":{\"type\":\"ASK_INFO\",\"prompt\":\"去哪里\",\"slot\":\"destination\",\"answerType\":\"PLACE\",\"completion\":\"RETURN_TO_CLOUD\"}}";
 @Test void negotiatedOperationKeepsDestinationAndCommandIdentity() throws Exception {
   var proposal = JSON.readValue(PROPOSAL, Map.class);
   var destination = Map.of("label","Museum","latitude",39.9,"longitude",116.4,"coordinateSystem","GCJ02");
   var command = Map.of("commandId","cmd-1","type","NAVIGATE","destination",destination);
   proposal.put("directive",Map.of("type","CONFIRM","prompt","Go?","completion","LOCAL_EXECUTE","objectId","obj-1","command",command));
   var reply = Map.of("kind","dialogue","dialogue",proposal,"segmentId","seg-1");
   var path = "/payload/dialogue/directive/command";
   assertEquals(JSON.valueToTree(command),JSON.readTree(GatewayCodec.encode("reply",reply)).at(path));
   var modern = JSON.readTree(GatewayCodec.encode("reply",reply,true)).at(path);
   assertEquals(JSON.valueToTree(Map.of("commandId","cmd-1","operationId","navigation.start","schemaVersion","1.0","arguments",Map.of("destination",destination))),modern);
 }
 @Test void typedProposalSurvivesActualCodec() throws Exception {
   var proposal=JSON.readValue(PROPOSAL, Map.class);
   var decoded=GatewayCodec.decode(GatewayCodec.encode("reply",Map.of("kind","dialogue","dialogue",proposal,"segmentId","seg-1","asrText","去博物馆")));
   assertEquals(proposal,((Map<?,?>)decoded.get("payload")).get("dialogue"));
 }
 @Test void controlEventsAreNotSpeechReplies() {
   var event=Map.of("sessionId","s-1","eventId","evt-1","event","ADOPT_PROPOSAL","businessTaskId","task-1","baseRevision",0,"proposalId","p-1");
   assertEquals(event, GatewayCodec.decode(GatewayCodec.encode("dialogue_event",event)).get("payload"));
   var receipt=Map.of("inReplyToEventId","evt-1","businessTaskId","task-1","status","ACCEPTED","committedRevision",1);
   assertEquals(receipt, GatewayCodec.decode(GatewayCodec.encode("dialogue_event_result",receipt)).get("payload"));
 }
 @Test void businessContextSurvivesActualCodecAndRejectsMixedLegacyIdentity() {
   var payload=new java.util.LinkedHashMap<String,Object>(Map.of("sessionId","s","sampleRate",16000,"channels",1,"encoding","pcm_s16le","businessContext", Map.of("businessTaskId","task-1","businessRevision",0,"expectationId","e-1")));
   assertEquals(payload,GatewayCodec.decode(GatewayCodec.encode("audio_start",payload)).get("payload"));
   payload.put("navigationTaskId","legacy");
   assertThrows(IllegalArgumentException.class,()->GatewayCodec.decode(JSON.writeValueAsString(Map.of("type","audio_start","payload",payload))));
 }
 @Test void dialogueRejectsLegacyIdentitiesAndControlReplyNeverPretendsToBeSpeech() throws Exception {
   var base=new java.util.LinkedHashMap<String,Object>(Map.of("kind","dialogue","dialogue",JSON.readValue(PROPOSAL,Map.class)));
   for(String key:java.util.List.of("navigationSelectionId","navigationTaskId","navigationTaskRevision","navigationInteractionId","taskDialogVersion")) {
     var mixed=new java.util.LinkedHashMap<>(base);mixed.put(key,"legacy");
     assertThrows(IllegalArgumentException.class,()->GatewayCodec.decode(JSON.writeValueAsString(Map.of("type","reply","payload",mixed))),key);
     assertThrows(IllegalArgumentException.class,()->GatewayCodec.encode("reply",mixed),key);
   }
   base.put("inReplyToEventId","evt-1");
   assertEquals("evt-1",((Map<?,?>)GatewayCodec.decode(GatewayCodec.encode("reply",base)).get("payload")).get("inReplyToEventId"));
   for(String key:java.util.List.of("segmentId","requestId","asrText")) {
     var mixed=new java.util.LinkedHashMap<>(base);mixed.put(key,"speech");
     assertThrows(IllegalArgumentException.class,()->GatewayCodec.encode("reply",mixed),key);
   }
 }
}
