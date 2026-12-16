package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.ToolCallTrace;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;

/** Bounded, request-owned diagnostic projection; never an archive of raw arguments or speech. */
public final class NavigationTrace implements ToolCallTrace {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final NavigationTrace NONE = new NavigationTrace(null, "", "");
    private static final Set<String> TERMS = Set.of("星巴克","瑞幸","肯德基","麦当劳","咖啡厅","咖啡店",
            "餐饮服务","购物服务","交通设施服务","火车站","高铁站","机场","博物馆","公园","充电站",
            "停车场","酒店","医院","药店","银行","超市","便利店","餐厅","商场","景区","汽车服务");
    private static final Set<String> TOOLS = Set.of("maps_text_search","maps_around_search","maps_geo",
            "maps_regeocode","maps_search_detail");
    // Exact public fixtures only. A facility suffix is not evidence that a name is public.
    private static final Set<String> PUBLIC_PLACES = Set.of("北京南站","北京西站","北京站","上海虹桥站",
            "上海站","广州南站","深圳北站","杭州东站","天安门","天安门广场","北京天安门广场","故宫博物院",
            "中国国家博物馆","上海博物馆","苏州博物馆","北京首都国际机场","北京大兴国际机场",
            "三亚凤凰国际机场","三亚凤凰国际机场T2航站楼","奥林匹克森林公园");
    private static final Set<String> PUBLIC_CITIES = Set.of("北京","北京市","上海","上海市","天津","天津市",
            "重庆","重庆市","广州","广州市","深圳","深圳市","杭州","杭州市","苏州","苏州市",
            "保定","保定市","三亚","三亚市","南京","南京市","成都","成都市","武汉","武汉市");
    private final TelemetryRecorder recorder;
    private final String utteranceId;
    private final String input;
    private final String callId = UUID.randomUUID().toString();
    private final Map<String,String> references = new LinkedHashMap<>();
    private int events;

    private NavigationTrace(TelemetryRecorder recorder, String id, String input) {
        this.recorder = recorder; this.utteranceId = id;
        this.input = input != null && input.length() <= 2000 ? input : "";
    }
    public static NavigationTrace create(TelemetryRecorder recorder, String id, String input) {
        return id == null || id.isBlank() ? NONE : new NavigationTrace(recorder,id,input);
    }
    static NavigationTrace from(ToolCallTrace trace) {
        return trace instanceof NavigationTrace navigation ? navigation : NONE;
    }
    @Override public String callId() { return callId; }

    private synchronized Map<String,Object> value(String field, String raw) {
        if (raw == null || raw.isBlank()) return Map.of("present",false);
        // Opaque references, not unsalted hashes of guessable homes/coordinates. Bound retained memory.
        String ref = raw.length() > 256 || references.size() >= 128 && !references.containsKey(raw)
                ? "overflow" : references.computeIfAbsent(raw, ignored -> "v"+(references.size()+1));
        boolean readable = publicLabel(field,raw);
        var out = new LinkedHashMap<String,Object>();
        out.put("ref",ref); out.put("present",true); out.put("redacted",!readable);
        out.put("matchedInput",!input.isEmpty() && raw.length() <= 80 && input.contains(raw));
        if (readable) out.put("label",raw);
        return out;
    }

    private static boolean publicLabel(String field, String text) {
        if (field.equals("address") || field.equals("id")) return false;
        if (TERMS.contains(text)) return true;
        if (field.equals("city") || field.equals("locationReferenceCity") || field.equals("district"))
            return PUBLIC_CITIES.contains(text);
        if (field.equals("brand") || field.equals("category") || field.equals("feature")) return false;
        return PUBLIC_PLACES.contains(text);
    }

    private Map<String,Object> projection(JsonNode args, boolean model) {
        var out = new LinkedHashMap<String,Object>();
        if (model && args.path("destinations").isArray()) {
            var stops = new ArrayList<Object>();
            for (int i=0;i<Math.min(5,args.path("destinations").size());i++) {
                var stop = new LinkedHashMap<String,Object>(); stop.put("stopIndex",i);
                stop.put("destination",value("destination",args.path("destinations").get(i).asText("")));
                var constraints = new LinkedHashMap<String,Object>();
                JsonNode c = args.path("constraints").path(i);
                for (String key : List.of("brand","category","alias","feature"))
                    if (c.has(key)) constraints.put(key,value(key,c.path(key).asText("")));
                if (c.path("openNow").isBoolean()) constraints.put("openNow",c.path("openNow").asBoolean());
                stop.put("constraints",constraints);stops.add(stop);
            }
            out.put("stops",stops);out.put("destinationCount",args.path("destinations").size());
        }
        for (String key : List.of("keywords","keyword","query","city","district","reference","entrance",
                "locationReferenceCity","address","id"))
            if (args.has(key)) out.put(key,value(key,args.path(key).asText("")));
        for (String key : List.of("limit","radius","offset","page","page_size","pageSize"))
            if (args.path(key).asText("").matches("[0-9]{1,9}")) out.put(key,Long.parseLong(args.path(key).asText()));
        if (Set.of("true","false").contains(args.path("citylimit").asText("")))
            out.put("citylimit",Boolean.parseBoolean(args.path("citylimit").asText()));
        out.put("locationPresent",args.hasNonNull("location"));
        String preference=args.path("routePreviewPreference").asText("");
        if (Set.of("DEFAULT","AVOID_CONGESTION","PREFER_HIGHWAYS","AVOID_HIGHWAYS","LESS_TOLLS","FASTEST").contains(preference)) out.put("routePreviewPreference",preference);
        out.put("chargingPlanPresent",args.has("chargingPlan"));
        return out;
    }
    private JsonNode parse(String raw) throws Exception {
        if (raw == null || raw.length()>65536) throw new IllegalArgumentException("oversize");
        return JSON.readTree(raw);
    }
    public void arguments(String phase, String args) {
        if (recorder == null) return;
        try { var out=projection(parse(args),true);out.put("phase",phase.equals("model")?"model":"bound");emit("navigation_arguments",out); }
        catch (Exception ignored) { emit("navigation_arguments",Map.of("status","invalid_or_oversize")); }
    }
    public void query(int stop, String tool, String args, long elapsedMs, String outcome, int count) {
        if (recorder == null) return;
        try {
            var out=projection(parse(args),false);out.put("stopIndex",stop);
            out.put("tool",TOOLS.contains(tool)?tool:"other");out.put("durationMs",Math.max(0,elapsedMs));
            out.put("outcome",Set.of("ok","error","qps_error","cancelled").contains(outcome)?outcome:"error");
            out.put("parsedResultCount",count);out.put("resultCountLimit",25);emit("navigation_query",out);
        } catch (Exception ignored) { emit("navigation_query",Map.of("stopIndex",stop,"status","invalid_or_oversize")); }
    }
    public void candidate(int stop,String phase,String name,String reason) {
        if (recorder == null) return;
        emit("navigation_candidate",Map.of("stopIndex",stop,"phase",code(phase),
                "candidate",value("candidate",name),"reason",code(reason)));
    }
    public void waitTime(int stop,long elapsedMs) {
        if (elapsedMs>0) emit("navigation_wait",Map.of("stopIndex",stop,"reason","poi_rate_limit","durationMs",elapsedMs));
    }
    public void stop(int stop,String outcome,int count) {
        emit("navigation_stop",Map.of("stopIndex",stop,"outcome",code(outcome),"candidateCount",count));
    }
    public void finish(String outcome,long elapsedMs) {
        emit("navigation_result",Map.of("outcome",code(outcome),"durationMs",Math.max(0,elapsedMs)));
    }
    private static String code(String code) {
        return code != null && code.matches("[a-z_]{1,48}") ? code : "other";
    }
    private synchronized void emit(String stage,Map<String,Object> payload) {
        if (recorder == null || events>200) return;
        var out=new LinkedHashMap<String,Object>();out.put("schemaVersion",1);out.put("callId",callId);
        out.put("sequence",++events);
        if (events==201) { stage="navigation_trace_truncated";out.put("limit",200); }
        else out.putAll(payload);
        try { recorder.record(utteranceId,stage,"info",out); } catch (RuntimeException ignored) { }
    }
}
