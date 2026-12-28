package com.autovoice.server.telemetry;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Read/query HTTP surface for Telemetry 2.0: overview, trends, turn list/detail, navigation
 * domain, slice compare and Live Tail SSE. Authentication and the role request attribute are
 * provided by {@link TelemetryAuthInterceptor}; this controller only consumes the role to
 * decide whether raw transcripts may be returned to an admin request.
 *
 * <p>Every endpoint is only registered when both {@code autovoice.telemetry.enabled} and
 * {@code autovoice.telemetry.v2-enabled} are true, so turning v2 off leaves no API beans.</p>
 */
@RestController
@RequestMapping("/api/v2/telemetry")
@ConditionalOnProperty(prefix = "autovoice.telemetry", name = {"enabled", "v2-enabled"}, havingValue = "true")
public class TelemetryV2QueryController {

    private static final Logger log = LoggerFactory.getLogger(TelemetryV2QueryController.class);

    private final TelemetryHttpPorts.Queries queries;
    private final TelemetryV2LivePublisher.Subscriptions broker;
    private final TelemetryProperties properties;

    public TelemetryV2QueryController(TelemetryHttpPorts.Queries queries, TelemetryV2LivePublisher.Subscriptions broker,
                                      TelemetryProperties properties) {
        this.queries = queries;
        this.broker = broker;
        this.properties = properties;
    }

    // ------------------------------------------------------------------ JSON endpoints

    @GetMapping("/overview")
    public ResponseEntity<Map<String, Object>> overview(
            @RequestParam("from") long from,
            @RequestParam("to") long to,
            @RequestParam(value = "flavor", required = false) String flavor,
            @RequestParam(value = "version", required = false) String version,
            @RequestParam(value = "entry", required = false) String entry,
            @RequestParam(value = "device", required = false) String device,
            @RequestParam(value = "domain", required = false) String domain,
            @RequestParam(value = "comparePrev", required = false, defaultValue = "false") boolean comparePrev) {
        return ok(queries.overview(filter(from, to, flavor, version, entry, device, domain), comparePrev));
    }

    @GetMapping("/trends")
    public ResponseEntity<Map<String, Object>> trends(
            @RequestParam("from") long from,
            @RequestParam("to") long to,
            @RequestParam(value = "flavor", required = false) String flavor,
            @RequestParam(value = "version", required = false) String version,
            @RequestParam(value = "entry", required = false) String entry,
            @RequestParam(value = "device", required = false) String device,
            @RequestParam(value = "domain", required = false) String domain,
            @RequestParam(value = "granularity", required = false, defaultValue = "5m") String granularity) {
        return ok(queries.trends(filter(from, to, flavor, version, entry, device, domain), granularity));
    }

    @GetMapping("/turns")
    public ResponseEntity<Map<String, Object>> turns(
            @RequestParam("from") long from,
            @RequestParam("to") long to,
            @RequestParam(value = "flavor", required = false) String flavor,
            @RequestParam(value = "version", required = false) String version,
            @RequestParam(value = "entry", required = false) String entry,
            @RequestParam(value = "device", required = false) String device,
            @RequestParam(value = "domain", required = false) String domain,
            @RequestParam(value = "q", required = false) String q,
            @RequestParam(value = "failure", required = false) String failure,
            @RequestParam(value = "route", required = false) String route,
            @RequestParam(value = "minTtfr", required = false) Long minTtfr,
            @RequestParam(value = "maxTtfr", required = false) Long maxTtfr,
            @RequestParam(value = "minTtfa", required = false) Long minTtfa,
            @RequestParam(value = "maxTtfa", required = false) Long maxTtfa,
            @RequestParam(value = "operation", required = false) String operation,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) String limit,
            @RequestParam(value = "abnormal", required = false) Boolean abnormal,
            HttpServletRequest request) {
        TelemetryV2QueryService.Filter filter = filter(from, to, flavor, version, entry, device, domain);
        TelemetryV2QueryService.TurnsQuery query = new TelemetryV2QueryService.TurnsQuery(filter, q, failure,
                route, minTtfr, maxTtfr, minTtfa, maxTtfa, operation, cursor, parseLimit(limit), abnormal);
        return ok(queries.turns(query, rawAuthorized(request)));
    }

    @GetMapping("/turns/{turnId}")
    public ResponseEntity<Map<String, Object>> detail(
            @PathVariable("turnId") String turnId,
            @RequestParam(value = "includeRaw", required = false, defaultValue = "true") boolean includeRaw,
            HttpServletRequest request) {
        return ok(queries.detail(turnId, includeRaw, rawAuthorized(request)));
    }

    @GetMapping("/domains/navigation")
    public ResponseEntity<Map<String, Object>> navigation(
            @RequestParam("from") long from,
            @RequestParam("to") long to,
            @RequestParam(value = "device", required = false) String device,
            @RequestParam(value = "flavor", required = false) String flavor,
            @RequestParam(value = "version", required = false) String version) {
        TelemetryV2QueryService.Filter filter = new TelemetryV2QueryService.Filter(from, to, flavor, version,
                null, device, "navigation");
        return ok(queries.navigation(filter));
    }

    @GetMapping("/compare")
    public ResponseEntity<Map<String, Object>> compare(
            @RequestParam("from") long from,
            @RequestParam("to") long to,
            @RequestParam("leftSpec") String leftSpec,
            @RequestParam("rightSpec") String rightSpec) {
        return ok(queries.compare(from, to, leftSpec, rightSpec));
    }

    // ------------------------------------------------------------------ Live Tail (SSE)

    /**
     * Registers an unbounded SSE stream. The broker sends the latest at most 20 turns that
     * match the optional device/flavor filters first, then live turn updates and a heartbeat
     * every 15 seconds. The browser supplies {@code X-Telemetry-Token} through fetch(), which
     * the configured interceptor validates before this method is reached.
     */
    @GetMapping(value = "/live", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> live(
            @RequestParam(value = "device", required = false) String device,
            @RequestParam(value = "flavor", required = false) String flavor,
            HttpServletRequest request) {
        SseEmitter emitter = broker.subscribe(device, flavor, queries.recentLiveTurns(device, flavor),
                rawAuthorized(request)).emitter();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noCache())
                .header("X-Accel-Buffering", "no")
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(emitter);
    }

    // ------------------------------------------------------------------ helpers

    private boolean rawAuthorized(HttpServletRequest request) {
        if (request == null) return false;
        Object role = request.getAttribute(TelemetryAuthInterceptor.ROLE_ATTRIBUTE);
        return TelemetryAuthInterceptor.ROLE_ADMIN.equals(role)
                && properties != null && properties.transcriptCaptureEnabled();
    }

    private static TelemetryV2QueryService.Filter filter(long from, long to, String flavor, String version,
                                                         String entry, String device, String domain) {
        return new TelemetryV2QueryService.Filter(from, to, flavor, version, entry, device, domain);
    }

    private static int parseLimit(String raw) {
        if (raw == null || raw.isBlank()) return TelemetryV2QueryService.DEFAULT_LIMIT;
        int limit;
        try {
            limit = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new TelemetryV2QueryService.BadRequest("limit must be an integer between 1 and "
                    + TelemetryV2QueryService.MAX_LIMIT);
        }
        if (limit < 1 || limit > TelemetryV2QueryService.MAX_LIMIT) {
            throw new TelemetryV2QueryService.BadRequest("limit must be between 1 and "
                    + TelemetryV2QueryService.MAX_LIMIT);
        }
        return limit;
    }

    private static ResponseEntity<Map<String, Object>> ok(Map<String, Object> body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String code, String message) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("message", message == null || message.isBlank() ? code : message);
        // Explicit JSON so an error raised from the SSE endpoint (which is negotiated as
        // text/event-stream) is still rendered as the consistent {error,message} body.
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON);
        if (status == HttpStatus.SERVICE_UNAVAILABLE) builder.header("Retry-After", "5");
        return builder.body(body);
    }

    @ExceptionHandler(TelemetryV2QueryService.BadRequest.class)
    public ResponseEntity<Map<String, Object>> onBadRequest(TelemetryV2QueryService.BadRequest e) {
        return error(HttpStatus.BAD_REQUEST, "bad_request", e.getMessage());
    }

    @ExceptionHandler(TelemetryV2QueryService.NotFound.class)
    public ResponseEntity<Map<String, Object>> onNotFound(TelemetryV2QueryService.NotFound e) {
        return error(HttpStatus.NOT_FOUND, "not_found", e.getMessage());
    }

    @ExceptionHandler(TelemetryV2QueryService.Busy.class)
    public ResponseEntity<Map<String, Object>> onBusy(TelemetryV2QueryService.Busy e) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "service_unavailable", e.getMessage());
    }

    @ExceptionHandler({MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class,
            ServletRequestBindingException.class})
    public ResponseEntity<Map<String, Object>> onBindingError(Exception e) {
        return error(HttpStatus.BAD_REQUEST, "bad_request", e.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> onUnexpected(Exception e) {
        log.error("telemetry v2 query failed", e);
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "internal telemetry query error");
    }
}
