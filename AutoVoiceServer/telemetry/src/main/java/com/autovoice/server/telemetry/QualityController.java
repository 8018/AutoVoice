package com.autovoice.server.telemetry;

import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/telemetry/quality")
@ConditionalOnExpression("${autovoice.telemetry.enabled:true} and ${autovoice.telemetry.quality-enabled:false}")
public class QualityController {
    private final QualityQueryService queries;

    public QualityController(TelemetryService telemetry) {
        queries = telemetry.qualityQueries();
    }

    @GetMapping("/summary")
    ResponseEntity<?> summary(@RequestParam("from") long from, @RequestParam("to") long to,
                              @RequestParam(value="device",required=false) String device) {
        return ok(queries.summary(new QualityWindow(device,from,to)));
    }

    @GetMapping("/rounds")
    ResponseEntity<?> rounds(@RequestParam("from") long from, @RequestParam("to") long to,
                             @RequestParam(value="device",required=false) String device,
                             @RequestParam("snapshot") String snapshot,
                             @RequestParam(value="page",defaultValue="1") int page,
                             @RequestParam Map<String,String> params) {
        var filters = new HashMap<>(params);
        filters.keySet().removeAll(Set.of("device","from","to","page","snapshot"));
        return ok(queries.rounds(new QualityWindow(device,from,to),snapshot,new QualityFilter(filters),page));
    }

    @GetMapping("/rounds/{id}")
    ResponseEntity<?> detail(@RequestParam("from") long from, @RequestParam("to") long to,
                             @RequestParam(value="device",required=false) String device,
                             @RequestParam("snapshot") String snapshot, @PathVariable("id") String id) {
        return ok(queries.detail(new QualityWindow(device,from,to),snapshot,id));
    }

    private static ResponseEntity<?> ok(Object body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @ExceptionHandler({org.springframework.web.bind.MissingServletRequestParameterException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
            IllegalArgumentException.class, QualityQueryService.Changed.class,
            QualityQueryService.Missing.class, QualityQueryService.Busy.class})
    ResponseEntity<?> handle(Exception e) {
        HttpStatus status = e instanceof QualityQueryService.Changed ? HttpStatus.CONFLICT :
                e instanceof QualityQueryService.Missing ? HttpStatus.NOT_FOUND :
                e instanceof QualityQueryService.Busy ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.BAD_REQUEST;
        var response = ResponseEntity.status(status).cacheControl(CacheControl.noStore());
        if (status == HttpStatus.SERVICE_UNAVAILABLE) response.header("Retry-After","5");
        return response.body(Map.of("error",status.name()));
    }
}
