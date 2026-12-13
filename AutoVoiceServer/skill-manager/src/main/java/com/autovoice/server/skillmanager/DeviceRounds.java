package com.autovoice.server.skillmanager;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

@RestController
@RequestMapping("/api/admin/studio")
public class DeviceRounds {
    private final String db;
    public DeviceRounds(@Value("${AUTOVOICE_TELEMETRY_DB_PATH:}") String db) { this.db=db; }
    record Round(String id,long start,String model,String input,String intent,String result,
                 Map<String,Long> offsets,Map<String,Long> spans) {}
    static final List<String> STAGES=List.of("utterance_start","vad_start","vad_end","device_arbiter_won",
            "execute","tts_play_start","tts_play_end","candidates_drawn","candidate_tapped",
            "map_launch_request","map_launch_accepted","map_launch_failed");

    @GetMapping("/devices")
    public List<Round> rounds(@RequestParam(defaultValue="") String id) throws SQLException, IOException {
        if(db.isBlank()) return List.of();
        var result=new ArrayList<Round>();
        try(var c=DriverManager.getConnection("jdbc:sqlite:"+Path.of(db).toUri()+"?mode=ro");
            var q=c.prepareStatement("SELECT utterance_id,start_ms FROM rounds WHERE start_ms IS NOT NULL AND "+
                    (id.isBlank()?"EXISTS(SELECT 1 FROM events e WHERE e.utterance_id=rounds.utterance_id AND e.stage='utterance_start')":"utterance_id=?")+
                    " ORDER BY start_ms DESC LIMIT 60");
            var events=c.prepareStatement("SELECT stage,payload_json FROM events WHERE utterance_id=? ORDER BY id")) {
            if(!id.isBlank()) q.setString(1,id);
            try(var rows=q.executeQuery()){
                while(rows.next()){
                    String key=rows.getString(1),model="",input="",intent="",outcome="";
                    events.setString(1,key);
                    var times=new LinkedHashMap<String,Long>();
                    try(var e=events.executeQuery()){
                        while(e.next()){
                            String stage=e.getString(1);
                            if(!STAGES.contains(stage)) continue;
                            var p=JSON.readTree(Objects.toString(e.getString(2),"{}"));
                            if(stage.equals("utterance_start")){
                                model=p.path("deviceModel").asText("");
                                input=p.path("source").asText("");
                            }
                            if(stage.equals("execute")){
                                intent=p.path("intent").asText("");
                                outcome=p.path("result").asText("");
                            }
                            if(p.path("deviceElapsedMs").isIntegralNumber())
                                times.merge(stage,p.get("deviceElapsedMs").asLong(),Math::min);
                        }
                    }
                    var spans=new LinkedHashMap<String,Long>();
                    var offsets=new LinkedHashMap<String,Long>();
                    String base=input.equals("explicit_text")?"utterance_start":"vad_end";
                    for(String stage:STAGES) {
                        diff(times,offsets,"utterance_start",stage,stage);
                        if(!List.of("utterance_start","vad_start","vad_end").contains(stage))
                            diff(times,spans,base,stage,stage);
                    }
                    diff(times,spans,"candidates_drawn","candidate_tapped","user_wait");
                    diff(times,spans,"candidate_tapped","map_launch_accepted","tap_to_launch");
                    if(!input.isEmpty()) result.add(new Round(key,rows.getLong(2),model,input,intent,outcome,offsets,spans));
                }
            }
        }
        return result;
    }
    private static void diff(Map<String,Long> times,Map<String,Long> dest,String from,String to,String key){
        Long a=times.get(from),b=times.get(to);
        if(a!=null && b!=null && b>=a) dest.put(key,b-a);
    }
}
