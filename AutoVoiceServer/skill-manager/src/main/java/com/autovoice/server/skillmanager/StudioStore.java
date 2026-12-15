package com.autovoice.server.skillmanager;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.sql.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;

/** Independent of live SkillRecord writes and gateway refresh notifications. */
@Repository
public class StudioStore {
    static final ObjectMapper JSON = new ObjectMapper();

    public record Tool(String source, long sourceRevision, ToolInfo spec) {}
    public record Binding(String source, long sourceRevision, String name) {}
    public record Example(String input, String expected, String requiredTool, String forbiddenTool,
                          List<Fixture> fixtures) {}
    public record Fixture(String name, JsonNode arguments, JsonNode result) {}
    public record Draft(String id, int revision, String name, String instructions,
                        List<Binding> bindings, List<Example> examples) {}
    public record State(List<Tool> tools, List<Draft> drafts, boolean ready) {}

    private final SqliteSkillStore store;
    public StudioStore(SqliteSkillStore store) throws SQLException {
        this.store = store;
        try (var c = store.connect(); var st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS studio_runs (seq INTEGER PRIMARY KEY, created INTEGER, snapshot TEXT, candidate TEXT, owner TEXT, idx INTEGER, mode TEXT, input TEXT, status TEXT, elapsed INTEGER, body TEXT)");
            st.execute("CREATE TABLE IF NOT EXISTS studio_reviews (seq INTEGER PRIMARY KEY, created INTEGER, snapshot TEXT, label TEXT, rules TEXT, applied INTEGER)");
            st.execute("CREATE TABLE IF NOT EXISTS studio_suites (suite_hash TEXT PRIMARY KEY,body TEXT NOT NULL)");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS studio_evaluations (
                        run_seq INTEGER PRIMARY KEY, suite_hash TEXT NOT NULL, case_id TEXT NOT NULL,
                        execution_mode TEXT NOT NULL, trial INTEGER NOT NULL, rollback_id INTEGER NOT NULL,
                        baseline_hash TEXT NOT NULL, candidate_hash TEXT NOT NULL, complete INTEGER NOT NULL,
                        body_hash TEXT NOT NULL)
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS studio_review_evidence (
                        review_seq INTEGER NOT NULL, run_seq INTEGER NOT NULL, baseline_hash TEXT NOT NULL,
                        candidate_hash TEXT NOT NULL, suite_hash TEXT NOT NULL, PRIMARY KEY(review_seq,run_seq))
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS studio_release_targets (
                        review_seq INTEGER PRIMARY KEY, candidate TEXT, rollback_id INTEGER NOT NULL,
                        baseline_hash TEXT NOT NULL, candidate_hash TEXT NOT NULL, suite_hash TEXT NOT NULL,
                        target_ids TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'pending', instances TEXT NOT NULL DEFAULT '[]')
                    """);
            st.execute("CREATE TABLE IF NOT EXISTS studio_drafts (id TEXT, revision INTEGER, body TEXT NOT NULL,"
                    + " PRIMARY KEY(id,revision))");
            st.execute("CREATE TABLE IF NOT EXISTS studio_catalog (source TEXT PRIMARY KEY, revision INTEGER,"
                    + " configured_at INTEGER NOT NULL, body TEXT NOT NULL)");
        }
    }

    static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid studio configuration");
    }

    public void importTools(SkillRecord source, List<ToolInfo> tools) throws IOException, SQLException {
        if (!"llm".equals(source.scope())) throw invalid();
        JsonNode selection = JSON.readTree(source.toolsJson());
        if (!selection.isArray()) throw invalid();
        Set<String> allowed = new HashSet<>();
        for (var item : selection) if (item.path("enabled").asBoolean()) allowed.add(item.path("name").asText());
        List<ToolInfo> visible = tools.stream().filter(t -> selection.isEmpty() || allowed.contains(t.name())).toList();
        try (var c = store.connect(); var q = c.prepareStatement(
                "INSERT INTO studio_catalog(source,revision,configured_at,body) VALUES(?,?,?,?)"
                + " ON CONFLICT(source) DO UPDATE SET revision=MAX(revision+1,excluded.revision),"
                + " configured_at=excluded.configured_at, body=excluded.body"
                + " WHERE body<>excluded.body OR configured_at<>excluded.configured_at")) {
            q.setString(1, source.id());
            q.setLong(2, source.updatedAt());
            q.setLong(3, source.updatedAt());
            q.setString(4, JSON.writeValueAsString(visible));
            q.executeUpdate();
        }
    }

    public State read(boolean ready) throws SQLException, IOException {
        var tools = new ArrayList<Tool>();
        var drafts = new ArrayList<Draft>();
        try (var c = store.connect(); var st = c.createStatement()) {
            c.setAutoCommit(false);
            try (var rows = st.executeQuery("SELECT source,revision,body FROM studio_catalog JOIN skills"
                    + " ON skills.id=source AND skills.updated_at=configured_at WHERE scope='llm' ORDER BY source")) {
                while (rows.next()) {
                    for (ToolInfo spec : JSON.readValue(rows.getString(3), ToolInfo[].class))
                        tools.add(new Tool(rows.getString(1), rows.getLong(2), spec));
                }
            }
            try (var rows = st.executeQuery("SELECT body FROM studio_drafts d WHERE revision="
                    + "(SELECT MAX(revision) FROM studio_drafts WHERE id=d.id) ORDER BY id")) {
                while (rows.next()) drafts.add(JSON.readValue(rows.getString(1), Draft.class));
            }
        }
        return new State(tools, drafts, ready);
    }

    public static List<Tool> resolve(List<Draft> drafts, List<Tool> catalog) {
        Map<String, Tool> unique = new LinkedHashMap<>();
        for (var d : drafts) for (var b : d.bindings()) {
            Tool tool = catalog.stream().filter(t -> t.source().equals(b.source())
                    && t.sourceRevision()==b.sourceRevision() && t.spec().name().equals(b.name()))
                    .findFirst().orElseThrow(StudioStore::invalid);
            Tool prior = unique.putIfAbsent(b.name(),tool);
            if (prior != null && !prior.equals(tool)) throw invalid();
        }
        return List.copyOf(unique.values());
    }

    public Draft save(Draft d) throws SQLException, IOException {
        if (d.id()==null || !d.id().matches("[a-zA-Z0-9_-]{1,64}") || d.revision()<0
                || d.name()==null || d.name().isBlank() || d.instructions()==null || d.instructions().isBlank()
                || d.bindings()==null || d.examples()==null || d.bindings().stream().anyMatch(Objects::isNull)
                || JSON.writeValueAsBytes(d).length>512000) throw invalid();
        for (Example e : d.examples()) {
            if (e==null || e.input()==null || e.input().isBlank() || e.fixtures()==null || e.expected()==null
                    || e.requiredTool()==null || e.forbiddenTool()==null
                    || (!e.requiredTool().isBlank() && e.requiredTool().equals(e.forbiddenTool()))) throw invalid();
            for (Fixture f : e.fixtures()) if (f==null || f.name()==null || f.name().isBlank()
                    || f.arguments()==null || !f.arguments().isObject() || f.result()==null) throw invalid();
        }
        var state = read(false);
        resolve(List.of(d), state.tools());
        var next = new Draft(d.id(),d.revision()+1,d.name().trim(),d.instructions(),d.bindings(),d.examples());
        try (var c = store.connect(); var q = c.prepareStatement(
                "INSERT INTO studio_drafts(id,revision,body) SELECT ?,?,? WHERE "
                + "(SELECT COALESCE(MAX(revision),0) FROM studio_drafts WHERE id=?)=?")) {
            q.setString(1,d.id());
            q.setInt(2,next.revision());
            q.setString(3,JSON.writeValueAsString(next));
            q.setString(4,d.id());
            q.setInt(5,d.revision());
            if (q.executeUpdate()!=1) throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        return next;
    }
}
