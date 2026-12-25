package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static com.autovoice.server.skillmanager.StudioStore.*;

/** Canonical immutable test data. Only opaque revisions and case IDs are exposed to clients. */
final class EvaluationSuiteStore {
    private final SqliteSkillStore store;
    EvaluationSuiteStore(SqliteSkillStore store) { this.store = store; }

    record Suite(String suiteHash,List<String> caseIds) {}
    record Case(String caseId,String input,JsonNode context,JsonNode history,String clock,JsonNode modelTurns,
                JsonNode fixtures,JsonNode assertions) {
        String group() { return assertions.path("group").asText(); }
        Set<String> forbidden() {
            var names = new HashSet<String>();
            for (var node : assertions.path("forbiddenTools")) names.add(node.asText());
            return Set.copyOf(names);
        }
    }
    static class InvalidRow extends RuntimeException {
        final int row;
        InvalidRow(int row,String message) { super(message); this.row = row; }
    }

    Suite save(JsonNode suite) throws SQLException, IOException {
        var rows = suite.path("cases");
        if (!rows.isArray() || rows.isEmpty() || JSON.writeValueAsBytes(suite).length > 8_000_000)
            throw new InvalidRow(0,"请选择有效的用例集");
        var ids = new LinkedHashSet<String>();
        int line = 0;
        for (JsonNode row : rows) {
            line++;
            if (!row.path("caseId").asText("").matches("[A-Za-z0-9_-]{1,64}") || !ids.add(row.path("caseId").asText()))
                throw new InvalidRow(line,"用例编号重复或无效");
            if (!row.path("input").isTextual() || row.path("input").asText().isBlank()
                    || !row.path("context").isObject() || !row.path("history").isArray()
                    || !row.path("fixtures").isArray() || !row.path("modelTurns").isArray())
                throw new InvalidRow(line,"用例格式不正确");
            try { Instant.parse(row.path("clock").asText()); }
            catch (java.time.DateTimeException ex) { throw new InvalidRow(line,"clock 应为 ISO 时间"); }
            for (var f : row.path("fixtures")) {
                if (!f.path("arguments").isObject() || !f.hasNonNull("result")
                        || !validSource(f.path("source").asText(), f.path("name").asText()))
                    throw new InvalidRow(line,"固定数据的来源、参数或工具无效");
            }
            if (!validAssertions(row.path("assertions"))) throw new InvalidRow(line,"请填写有效的业务断言");
        }
        String body = JSON.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .writeValueAsString(JSON.convertValue(suite,Object.class));
        String hash = RuntimeManifest.sha256(body);
        try (var c=store.connect();var q=c.prepareStatement("INSERT OR IGNORE INTO studio_suites VALUES(?,?)")) {
            q.setString(1,hash); q.setString(2,body); q.executeUpdate();
        }
        return new Suite(hash,List.copyOf(ids));
    }

    private boolean validSource(String source,String name) throws IOException {
        if (name.isBlank()) return false;
        if (source.equals("deepseek-search") || source.equals("amap-rest")) return true;
        var record = store.findById(source);
        if (record==null || !record.enabled() || !"llm".equals(record.scope())) return false;
        JsonNode selected = JSON.readTree(record.toolsJson());
        if (selected.isArray() && selected.isEmpty()) return true; // The verified runtime checks auto-discovered names.
        for (var tool : selected)
            if (name.equals(tool.path("name").asText()) && tool.path("enabled").asBoolean()) return true;
        return false;
    }

    private static boolean validAssertions(JsonNode a) {
        if (!a.isObject() || !Set.of("target","regression","forbidden").contains(a.path("group").asText())
                || a.size()<2) return false;
        for (var fields=a.fields();fields.hasNext();) {
            var entry = fields.next();
            var value = entry.getValue();
            switch(entry.getKey()) {
                case "group" -> {}
                case "noTools" -> { if (!value.isBoolean() || !value.asBoolean()) return false; }
                case "intent" -> { if (!value.isTextual() || value.asText().isBlank()) return false; }
                case "calls","arguments" -> {
                    if (!value.isObject() || value.isEmpty()) return false;
                    for (var fields2=value.fields(); fields2.hasNext();) {
                        var f=fields2.next();
                        if(f.getKey().isBlank())return false;
                        if ("calls".equals(entry.getKey())) {
                            if (!f.getValue().isInt() || f.getValue().asInt()<0) return false;
                        } else if (!f.getValue().isObject() || f.getValue().isEmpty()) return false;
                    }
                }
                case "replyContains","replyExcludes","candidateContains","forbiddenTools" -> {
                    if (!value.isArray() || value.isEmpty()) return false;
                    for (var item : value) if (!item.isTextual() || item.asText().isBlank()) return false;
                }
                default -> { return false; }
            }
        }
        return true;
    }

    List<Case> read(String hash) throws SQLException,IOException {
        try (var c=store.connect();var q=c.prepareStatement("SELECT body FROM studio_suites WHERE suite_hash=?")) {
            q.setString(1,hash);
            try(var r=q.executeQuery()) {
                if (!r.next()) throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED,"缺少冻结用例");
                String body = r.getString(1);
                if (!RuntimeManifest.sha256(body).equals(hash)) throw invalid();
                var rows = new ArrayList<Case>();
                for (var row: JSON.readTree(body).get("cases"))
                    rows.add(new Case(row.path("caseId").asText(),row.path("input").asText(),row.get("context"),
                            row.get("history"),row.path("clock").asText(),row.get("modelTurns"),row.get("fixtures"),row.get("assertions")));
                return List.copyOf(rows);
            }
        }
    }
}
