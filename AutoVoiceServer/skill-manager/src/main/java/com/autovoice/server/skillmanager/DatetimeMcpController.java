package com.autovoice.server.skillmanager;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;

/**
 * 内置日期/时间查询 MCP Streamable HTTP 端点（/mcp/datetime）。
 * 实现 JSON-RPC 2.0（initialize / notifications/initialized / ping / tools/list / tools/call），
 * 可直接在 skill 管理平台中发现、启停并下发给语音网关的大模型使用。
 */
@RestController
@RequestMapping(DatetimeMcpController.PATH)
public class DatetimeMcpController extends BuiltinMcpController {

    public static final String PATH = "/mcp/datetime";
    public static final String TOOL_NAME = "get_current_datetime";
    public static final String DEFAULT_TIMEZONE = "Asia/Shanghai";

    private static final int MAX_OFFSET_DAYS = 36_500;
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter DATETIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final Map<String, String> TIMEZONE_ALIASES = Map.ofEntries(
            Map.entry("北京", "Asia/Shanghai"),
            Map.entry("上海", "Asia/Shanghai"),
            Map.entry("中国", "Asia/Shanghai"),
            Map.entry("广州", "Asia/Shanghai"),
            Map.entry("深圳", "Asia/Shanghai"),
            Map.entry("成都", "Asia/Shanghai"),
            Map.entry("beijing", "Asia/Shanghai"),
            Map.entry("shanghai", "Asia/Shanghai"),
            Map.entry("china", "Asia/Shanghai"),
            Map.entry("cst", "Asia/Shanghai"),
            Map.entry("香港", "Asia/Hong_Kong"),
            Map.entry("hongkong", "Asia/Hong_Kong"),
            Map.entry("hong kong", "Asia/Hong_Kong"),
            Map.entry("台北", "Asia/Taipei"),
            Map.entry("taipei", "Asia/Taipei"),
            Map.entry("新加坡", "Asia/Singapore"),
            Map.entry("singapore", "Asia/Singapore"),
            Map.entry("东京", "Asia/Tokyo"),
            Map.entry("日本", "Asia/Tokyo"),
            Map.entry("tokyo", "Asia/Tokyo"),
            Map.entry("首尔", "Asia/Seoul"),
            Map.entry("韩国", "Asia/Seoul"),
            Map.entry("seoul", "Asia/Seoul"),
            Map.entry("伦敦", "Europe/London"),
            Map.entry("英国", "Europe/London"),
            Map.entry("london", "Europe/London"),
            Map.entry("巴黎", "Europe/Paris"),
            Map.entry("法国", "Europe/Paris"),
            Map.entry("paris", "Europe/Paris"),
            Map.entry("柏林", "Europe/Berlin"),
            Map.entry("德国", "Europe/Berlin"),
            Map.entry("berlin", "Europe/Berlin"),
            Map.entry("纽约", "America/New_York"),
            Map.entry("newyork", "America/New_York"),
            Map.entry("new york", "America/New_York"),
            Map.entry("洛杉矶", "America/Los_Angeles"),
            Map.entry("旧金山", "America/Los_Angeles"),
            Map.entry("los angeles", "America/Los_Angeles"),
            Map.entry("san francisco", "America/Los_Angeles"),
            Map.entry("芝加哥", "America/Chicago"),
            Map.entry("chicago", "America/Chicago"),
            Map.entry("悉尼", "Australia/Sydney"),
            Map.entry("sydney", "Australia/Sydney"),
            Map.entry("迪拜", "Asia/Dubai"),
            Map.entry("dubai", "Asia/Dubai"),
            Map.entry("utc", "UTC"),
            Map.entry("gmt", "UTC"));

    private static final String INPUT_SCHEMA_JSON = """
            {
              "type": "object",
              "properties": {
                "timezone": {
                  "type": "string",
                  "description": "可选，IANA 时区 ID（如 Asia/Shanghai、America/New_York、UTC）或常见城市名（如 北京、上海、东京、纽约、伦敦），默认 Asia/Shanghai"
                },
                "offsetDays": {
                  "type": "integer",
                  "description": "可选，相对今天的偏移天数（0=今天，1=明天，2=后天，-1=昨天，7=一周后），默认 0"
                }
              }
            }
            """;

    private final Clock clock;

    @Autowired
    public DatetimeMcpController() {
        this(Clock.systemUTC());
    }

    DatetimeMcpController(Clock clock) {
        this.clock = clock;
    }

    @Override protected String serverName() { return "datetime"; }
    @Override protected String toolName() { return TOOL_NAME; }
    @Override protected String schema() { return INPUT_SCHEMA_JSON; }
    @Override protected String description() {
        return "查询当前日期、时间、星期和时段；支持指定时区或城市（默认 Asia/Shanghai）以及相对天数偏移（如 1=明天、-1=昨天）。";
    }

    @Override
    protected ResponseEntity<String> call(JsonNode id, String sessionId, JsonNode args) {
        String rawTimezone = args.path("timezone").asText("");
        ZoneId zone;
        try {
            zone = resolveZone(rawTimezone);
        } catch (Exception e) {
            return jsonResponse(HttpStatus.OK, sessionId,
                    rpcResult(id, toolError("不支持的时区或城市：" + rawTimezone)));
        }
        int offsetDays = 0;
        JsonNode offsetNode = args.get("offsetDays");
        if (offsetNode != null && !offsetNode.isNull()) {
            if (!offsetNode.canConvertToInt()) {
                return jsonResponse(HttpStatus.OK, sessionId,
                        rpcResult(id, toolError("offsetDays 必须是整数")));
            }
            offsetDays = offsetNode.intValue();
            if (offsetDays < -MAX_OFFSET_DAYS || offsetDays > MAX_OFFSET_DAYS) {
                return jsonResponse(HttpStatus.OK, sessionId,
                        rpcResult(id, toolError("offsetDays 超出允许范围（-" + MAX_OFFSET_DAYS
                                + " 到 " + MAX_OFFSET_DAYS + "）")));
            }
        }
        ObjectNode payload = buildDatetimePayload(zone, offsetDays);
        ObjectNode result = MAPPER.createObjectNode();
        ArrayNode content = result.putArray("content");
        content.addObject().put("type", "text").put("text", payload.toString());
        result.put("isError", false);
        return jsonResponse(HttpStatus.OK, sessionId, rpcResult(id, result));
    }

    private ObjectNode buildDatetimePayload(ZoneId zone, int offsetDays) {
        ZonedDateTime target = ZonedDateTime.now(clock).withZoneSameInstant(zone).plusDays(offsetDays);
        String weekday = chineseWeekday(target.getDayOfWeek());
        String period = chinesePeriod(target.getHour());
        String summary = String.format(Locale.ROOT, "%d年%d月%d日 %s %s%02d点%02d分（%s）",
                target.getYear(), target.getMonthValue(), target.getDayOfMonth(),
                weekday, period, target.getHour(), target.getMinute(), zone.getId());
        if (offsetDays != 0) {
            summary += String.format(Locale.ROOT, "，相对今天偏移 %+d 天", offsetDays);
        }

        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("date", target.format(DATE_FMT));
        payload.put("time", target.format(TIME_FMT));
        payload.put("datetime", target.format(DATETIME_FMT));
        payload.put("iso", target.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        payload.put("year", target.getYear());
        payload.put("month", target.getMonthValue());
        payload.put("day", target.getDayOfMonth());
        payload.put("hour", target.getHour());
        payload.put("minute", target.getMinute());
        payload.put("second", target.getSecond());
        payload.put("weekday", weekday);
        payload.put("period", period);
        payload.put("timezone", zone.getId());
        payload.put("utcOffset", target.getOffset().getId());
        payload.put("offsetDays", offsetDays);
        payload.put("epochMillis", target.toInstant().toEpochMilli());
        payload.put("summary", summary);
        return payload;
    }

    static ZoneId resolveZone(String rawTimezone) {
        if (rawTimezone == null || rawTimezone.isBlank()) {
            return ZoneId.of(DEFAULT_TIMEZONE);
        }
        String trimmed = rawTimezone.trim();
        String aliased = TIMEZONE_ALIASES.get(trimmed.toLowerCase(Locale.ROOT));
        if (aliased != null) {
            return ZoneId.of(aliased);
        }
        String directAlias = TIMEZONE_ALIASES.get(trimmed);
        if (directAlias != null) {
            return ZoneId.of(directAlias);
        }
        return ZoneId.of(trimmed);
    }

    private static String chineseWeekday(DayOfWeek dow) {
        return switch (dow) {
            case MONDAY -> "星期一";
            case TUESDAY -> "星期二";
            case WEDNESDAY -> "星期三";
            case THURSDAY -> "星期四";
            case FRIDAY -> "星期五";
            case SATURDAY -> "星期六";
            case SUNDAY -> "星期日";
        };
    }

    private static String chinesePeriod(int hour) {
        if (hour < 5) return "凌晨";
        if (hour < 8) return "早上";
        if (hour < 12) return "上午";
        if (hour < 14) return "中午";
        if (hour < 18) return "下午";
        if (hour < 19) return "傍晚";
        return "晚上";
    }
}
