package com.autovoice.server.telemetry;

import com.autovoice.server.telemetry.TelemetryV2QueryService.BadRequest;
import com.autovoice.server.telemetry.TelemetryV2QueryService.NotFound;
import com.autovoice.server.telemetry.TelemetryV2QueryService.TurnsQuery;
import static com.autovoice.server.telemetry.TelemetryV2SqlSupport.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.*;

/** Prepare validated turn queries before the shared read boundary opens a connection. */
final class TelemetryV2TurnQueries {
    private TelemetryV2TurnQueries() {}

    /** {@code GET /turns}. {@code rawAuthorized} is true only for admin + transcript capture. */
    static SqlWork<Map<String, Object>> turns(TurnsQuery query, boolean rawAuthorized) {
        if (query == null) throw new BadRequest("query is required");
        TelemetryV2QueryService.validateWindow(query.filter().from(), query.filter().to());
        // Cursor validation must fail with 400 even when the schema has not been created yet.
        Cursor cursor = query.cursor() == null ? null : Cursor.decode(query.cursor());
        return tx -> {
            LinkedHashMap<String, Object> out = new LinkedHashMap<>();
            if (!tx.has(FACTS)) {
                out.put("items", List.of());
                out.put("total", 0L);
                out.put("nextCursor", null);
                return out;
            }
            Connection c = tx.c;
            boolean hasReply = tx.hasColumn(FACTS, "reply_text");
            Where base = turnsWhere(query, rawAuthorized, hasReply, null);
            long total = countFacts(c, base);
            List<Map<String, Object>> items = new ArrayList<>();
            boolean more = false;
            if (total > 0) {
                Where page = turnsWhere(query, rawAuthorized, hasReply, cursor);
                try (PreparedStatement ps = c.prepareStatement("SELECT " + TelemetryV2RowMappers.factColumns(hasReply) + " FROM v2_turn_facts"
                        + page.sql() + " ORDER BY start_epoch_ms DESC, turn_id DESC LIMIT ?")) {
                    bind(ps, page.args);
                    ps.setInt(page.args.size() + 1, query.limit() + 1);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            if (items.size() < query.limit()) items.add(TelemetryV2RowMappers.factMap(rs, rawAuthorized, hasReply));
                            else {
                                more = true;
                                break;
                            }
                        }
                    }
                }
            }
            String nextCursor = null;
            if (more && !items.isEmpty()) {
                Map<String, Object> last = items.get(items.size() - 1);
                nextCursor = Cursor.encode((Long) last.get("startEpochMs"), (String) last.get("turnId"));
            }
            out.put("items", items);
            out.put("total", total);
            out.put("nextCursor", nextCursor);
            return out;
        };
    }

    private static Where turnsWhere(TurnsQuery q, boolean rawAuthorized, boolean hasReply, Cursor cursor) {
        Where w = factsWhere(q.filter());
        if (q.q() != null) {
            String pattern = "%" + escapeLike(q.q()) + "%";
            StringBuilder clause = new StringBuilder("(turn_id LIKE ? ESCAPE '\\' OR device_id LIKE ? ESCAPE '\\' "
                    + "OR operation_id LIKE ? ESCAPE '\\'");
            List<Object> args = new ArrayList<>();
            args.add(pattern);
            args.add(pattern);
            args.add(pattern);
            if (rawAuthorized) {
                clause.append(" OR asr_cloud LIKE ? ESCAPE '\\' OR asr_local LIKE ? ESCAPE '\\'");
                args.add(pattern);
                args.add(pattern);
                if (hasReply) {
                    clause.append(" OR reply_text LIKE ? ESCAPE '\\'");
                    args.add(pattern);
                }
            }
            clause.append(")");
            w.add(clause.toString(), args.toArray());
        }
        if (q.failure() != null) w.add("primary_failure = ?", q.failure());
        if (q.route() != null) w.add("final_route = ?", q.route());
        if (Boolean.TRUE.equals(q.abnormal())) w.add("primary_failure <> 'none'");
        if (q.minTtfr() != null) w.add("(ttfr_ms IS NOT NULL AND ttfr_ms >= ?)", q.minTtfr());
        if (q.maxTtfr() != null) w.add("(ttfr_ms IS NOT NULL AND ttfr_ms <= ?)", q.maxTtfr());
        if (q.minTtfa() != null) w.add("(ttfa_ms IS NOT NULL AND ttfa_ms >= ?)", q.minTtfa());
        if (q.maxTtfa() != null) w.add("(ttfa_ms IS NOT NULL AND ttfa_ms <= ?)", q.maxTtfa());
        if (q.operation() != null) w.add("operation_id = ?", q.operation());
        if (cursor != null) {
            w.add("(start_epoch_ms < ? OR (start_epoch_ms = ? AND turn_id < ?))",
                    cursor.startEpochMs(), cursor.startEpochMs(), cursor.turnId());
        }
        return w;
    }

    private static String escapeLike(String text) {
        return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private record Cursor(long startEpochMs, String turnId) {
        static String encode(long startEpochMs, String turnId) {
            String raw = startEpochMs + "|" + turnId;
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        }

        static Cursor decode(String encoded) {
            try {
                String raw = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
                int bar = raw.indexOf('|');
                if (bar <= 0 || bar == raw.length() - 1) throw new BadRequest("invalid cursor");
                long start = Long.parseLong(raw.substring(0, bar));
                String turnId = raw.substring(bar + 1);
                if (turnId.isEmpty()) throw new BadRequest("invalid cursor");
                return new Cursor(start, turnId);
            } catch (IllegalArgumentException e) {
                throw new BadRequest("invalid cursor");
            }
        }
    }

    static SqlWork<Map<String, Object>> detail(ObjectMapper mapper, String turnId, boolean includeRaw, boolean rawAuthorized) {
        if (turnId == null || turnId.isBlank()) throw new NotFound("turn not found");
        return tx -> {
            if (!tx.has(FACTS)) throw new NotFound("turn not found");
            Connection c = tx.c;
            boolean hasReply = tx.hasColumn(FACTS, "reply_text");
            Map<String, Object> fact;
            try (PreparedStatement ps = c.prepareStatement("SELECT " + TelemetryV2RowMappers.factColumns(hasReply)
                    + " FROM v2_turn_facts WHERE turn_id = ?")) {
                ps.setString(1, turnId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) throw new NotFound("turn not found");
                    fact = TelemetryV2RowMappers.factMap(rs, rawAuthorized, hasReply);
                }
            }
            List<Map<String, Object>> events = List.of();
            List<Map<String, Object>> operations = List.of();
            if (includeRaw) {
                events = new ArrayList<>();
                if (tx.has(RAW)) {
                    try (PreparedStatement ps = c.prepareStatement("SELECT id, event_uid, turn_id, session_id, "
                            + "device_id, span_id, parent_span_id, emitter, stage, phase, event_epoch_ms, "
                            + "device_mono_ms, duration_ms, level, result, reason, domain, operation_id, "
                            + "payload_json, received_ms FROM v2_raw_events WHERE turn_id = ? "
                            + "ORDER BY (device_mono_ms IS NULL), device_mono_ms, event_epoch_ms, id")) {
                        ps.setString(1, turnId);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) events.add(TelemetryV2RowMappers.eventMap(mapper, rs, rawAuthorized));
                        }
                    }
                }
                operations = new ArrayList<>();
                if (tx.has(OPS)) {
                    try (PreparedStatement ps = c.prepareStatement("SELECT operation_uid, turn_id, device_id, "
                            + "app_flavor, app_version, domain, operation_name, outcome, duration_ms, "
                            + "finished_epoch_ms, created_ms FROM v2_domain_operations WHERE turn_id = ? "
                            + "ORDER BY finished_epoch_ms, operation_uid")) {
                        ps.setString(1, turnId);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) operations.add(TelemetryV2RowMappers.domainOperationMap(rs));
                        }
                    }
                }
            }
            LinkedHashMap<String, Object> out = new LinkedHashMap<>();
            out.put("fact", fact);
            out.put("events", events);
            out.put("domainOperations", operations);
            return out;
        };
    }
}
