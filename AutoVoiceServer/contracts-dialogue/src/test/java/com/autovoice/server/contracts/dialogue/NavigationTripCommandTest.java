package com.autovoice.server.contracts.dialogue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NavigationTripCommandTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    @Test void sharedOrderedTripFixturesBindActualParser() throws Exception {
        try(var stream=getClass().getResourceAsStream("/business-dialogue-ordered-trip-v1.json")) {
            assertNotNull(stream);
            for(var row:JSON.readTree(stream)) {
                if(row.path("valid").asBoolean())assertEquals(row.get("value"),JSON.readTree(JSON.writeValueAsString(DialogueProposal.parse(row.get("value")))));
                else assertThrows(IllegalArgumentException.class,()->DialogueProposal.parse(row.get("value")),row.path("id").asText());
            }
        }
    }
    private ObjectNode proposal() throws Exception {
        return (ObjectNode)JSON.readTree("""
          {"businessTaskId":"task","baseRevision":0,"nextRevision":1,"proposalId":"p","expectationId":"e","domain":"navigation","expiresAtMs":1800000000000,
          "directive":{"type":"CONFIRM","prompt":"北京站，再去天安门，最后到北京南站；确认吗？","completion":"RETURN_TO_CLOUD","objectId":"trip",
          "command":{"commandId":"cmd","type":"NAVIGATE_TRIP","destination":{"label":"北京南站","latitude":39.865,"longitude":116.379,"coordinateSystem":"GCJ02"},
          "waypoints":[{"label":"北京站","latitude":39.902,"longitude":116.428,"coordinateSystem":"WGS84"},{"label":"天安门","latitude":39.908,"longitude":116.397,"coordinateSystem":"GCJ02"}]}}}
          """);
    }
    private ObjectNode command(ObjectNode p){return (ObjectNode)p.path("directive").path("command");}
    @Test void orderedMixedCoordinatesRoundTripWithoutDroppingStops() throws Exception {
        var p=proposal();assertEquals(p,JSON.readTree(JSON.writeValueAsString(DialogueProposal.parse(p))));
    }
    @Test void reorderedTripIsADifferentCommand() throws Exception {
        var p=proposal();var q=p.deepCopy();var a=(com.fasterxml.jackson.databind.node.ArrayNode)command(q).get("waypoints");
        var first=a.remove(0);a.add(first);
        assertNotEquals(((DialogueProposal.Confirm)DialogueProposal.parse(p).directive()).command(),((DialogueProposal.Confirm)DialogueProposal.parse(q).directive()).command());
    }
    @Test void invalidTripShapesDoNotBecomeSingleDestinationCommands() throws Exception {
        for(String stops:new String[]{"[]","null","{}","[null]"}) {
            var p=proposal();command(p).set("waypoints",JSON.readTree(stops));assertThrows(IllegalArgumentException.class,()->DialogueProposal.parse(p));
        }
        var p=proposal();command(p).put("type","NAVIGATE");assertThrows(IllegalArgumentException.class,()->DialogueProposal.parse(p));
    }
    @Test void tooManyDuplicateAndMalformedWaypointsAreRejected() throws Exception {
        var p=proposal();var a=(com.fasterxml.jackson.databind.node.ArrayNode)command(p).get("waypoints");
        a.add(a.get(0).deepCopy());assertThrows(IllegalArgumentException.class,()->DialogueProposal.parse(p));
        var q=proposal();((ObjectNode)command(q).path("waypoints").get(0)).put("latitude",91);assertThrows(IllegalArgumentException.class,()->DialogueProposal.parse(q));
        var r=proposal();((ObjectNode)command(r).path("waypoints").get(0)).put("execute",true);assertThrows(IllegalArgumentException.class,()->DialogueProposal.parse(r));
    }
}
