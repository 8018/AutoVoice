package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformModel.*;

import com.autovoice.server.contracts.skill.SkillRouter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.sql.SQLException;
import java.util.*;

/**
 * Idempotent migration from legacy skills/drafts/catalog/settings into unified platform objects.
 * Only verifiable live configuration may become the initial active release.
 */
final class SkillPlatformMigrator {
    private final SqliteSkillStore legacy;
    private final SkillPlatformStore store;
    private final SkillManifestCompiler compiler;
    private final java.util.function.LongSupplier clock;

    SkillPlatformMigrator(SqliteSkillStore legacy, SkillPlatformStore store, SkillManifestCompiler compiler,
                          java.util.function.LongSupplier clock) {
        this.legacy = legacy;
        this.store = store;
        this.compiler = compiler;
        this.clock = clock;
        this.store.migrated();
    }

    MigrationReport migrate() {
        var catalog = new Catalog();
        var snapshots = new HashMap<StudioStore.Draft, SkillRevision>();
        var existing = store.migrationReport();
        if (existing != null && existing.switchAllowed()
                && !store.setting("platform_active_manifest", "").isBlank()) {
            // Repeat migration adds only previously unseen legacy rows (for example built-in
            // seeders that ran after startup); it never rewrites the active baseline.
            try {
                copyConnections();
                copyTools(catalog);
                copySkills(catalog, snapshots);
                copyPrompts();
            } catch (SQLException | IOException ignored) {
                // Keep the verified active baseline even if a sync read fails.
            }
            return existing;
        }
        int[] counts = new int[4];
        try {
            counts[0] = copyConnections();
            counts[1] = copyTools(catalog);
            counts[2] = copySkills(catalog, snapshots);
            counts[3] = copyPrompts();
        } catch (SQLException | IOException failure) {
            var report = new MigrationReport(clock.getAsLong(), false,
                    List.of(new MigrationIssue("migration_failed", "legacy", String.valueOf(failure.getMessage()))),
                    0, 0, 0, 0, "");
            store.markMigrated(report);
            return report;
        }
        var issues = new LinkedHashSet<MigrationIssue>();
        detectStructuredIssues(issues);

        // Build the initial baseline only from verifiable legacy live configuration.
        var active = new LinkedHashMap<String, Integer>();
        var seen = new HashSet<String>();
        for (var draft : legacyActiveRules(issues)) {
            if (!seen.add(draft.id())) {
                issues.add(new MigrationIssue("duplicate_active_rule", "studio_active",
                        "legacy active rules contain duplicate skill ids"));
                continue;
            }
            var matched = snapshots.get(publication(draft));
            if (matched == null) {
                issues.add(new MigrationIssue("unmappable_active_skill", draft.id(),
                        "no verified migration target for active snapshot"));
                continue;
            }
            issues.addAll(matched.bindingIssues());
            if (!SkillRouter.isSupportedRange(inferRange(matched))) {
                var tools = knownToolRanges(matched.bindings());
                String reason = new HashSet<>(tools.values()).size() > 1
                        ? "conflicting tool ranges: " + tools
                        : "legacy active skill has no unambiguous business range; assign a range before switching";
                issues.add(new MigrationIssue("unmappable_active_skill", draft.id(), reason));
                continue;
            }
            active.put(draft.id(), matched.revision());
        }
        boolean switchAllowed = issues.isEmpty();
        String initialHash = "";
        if (switchAllowed) {
            ObjectNode changes = JSON.createObjectNode();
            changes.put("initial", true);
            var tools = changes.putArray("tools");
            for (var tool : catalog.targets.values())
                tools.addObject().put("connectionId", tool.connectionId()).put("name", tool.name());
            var connections = changes.putArray("connections");
            for (var connection : store.connections()) connections.add(connection.id());
            changes.putArray("prompts").add("business").add("chat");
            var skills = changes.putArray("skills");
            active.forEach((id, revision) -> skills.addObject().put("id", id).put("revision", revision));
            String businessRaw = store.promptValue("business", latestPromptRevision("business"));
            String chatRaw = store.promptValue("chat", latestPromptRevision("chat"));
            var compiled = compiler.compile(null, businessRaw, chatRaw, changes, 0L, "initial");
            if (!compiled.blockers().isEmpty()) {
                switchAllowed = false;
                for (String blocker : compiled.blockers()) {
                    issues.add(new MigrationIssue("baseline_blocker", blocker, "initial manifest cannot be compiled"));
                }
            } else {
                initialHash = compiled.manifest().contentHash();
                legacy.serializedTransaction(() -> {
                    new ConnectionPinWriter(store).freeze(compiled.manifest());
                    store.setSetting("platform_active_manifest", canonical(compiled.manifest()));
                    store.setSetting("platform_active_release_seq", "0");
                    store.setSetting("platform_active_release_id", "initial");
                    store.setSetting("platform_business_prompt", compiled.businessPrompt());
                    store.setSetting("platform_chat_prompt", compiled.chatPrompt());
                    store.setSetting("platform_business_prompt_raw", businessRaw);
                    store.setSetting("platform_chat_prompt_raw", chatRaw);
                    store.setSetting("platform_business_active_revision", Integer.toString(latestPromptRevision("business")));
                    store.setSetting("platform_chat_active_revision", Integer.toString(latestPromptRevision("chat")));
                    store.setSetting("platform_tool_dependencies", canonical(compiled.dependency()));
                    store.setSetting("platform_manifest_by_hash_" + compiled.manifest().contentHash(), canonical(compiled.manifest()));
                    store.setSetting("platform_prompts_by_manifest_" + compiled.manifest().contentHash(),
                            canonical(Map.of("business", compiled.businessPrompt(), "chat", compiled.chatPrompt())));
                    store.setSetting("platform_release_meta_0", canonical(Map.of(
                            "prompts", Map.of("business", compiled.businessPrompt(), "chat", compiled.chatPrompt()),
                            "candidateHash", compiled.manifest().contentHash(), "baselineHash", "",
                            "dependencyHash", compiled.dependencyHash())));
                    return null;
                });
            }
        }
        var report = new MigrationReport(clock.getAsLong(), switchAllowed, List.copyOf(issues),
                counts[0], counts[1], counts[2], counts[3], initialHash);
        store.replaceMigrationIssues(List.copyOf(issues));
        store.markMigrated(report);
        return report;
    }

    private int latestPromptRevision(String scope) {
        var revisions = store.promptRevisions(scope);
        return revisions.isEmpty() ? 0 : ((Number) revisions.getLast().get("revision")).intValue();
    }

    private int copyConnections() throws SQLException {
        var records = new ArrayList<SkillRecord>();
        try (var c = legacy.connect(); var st = c.createStatement();
             var r = st.executeQuery("SELECT * FROM skills ORDER BY id")) {
            while (r.next()) records.add(SqliteSkillStore.map(r));
        }
        int count = 0;
        for (var record : records) {
            if (store.connection(record.id()) == null) {
                var revision = new ConnectionRevision(record.id(), 1, record.name(), record.description(),
                        record.scope(), record.mcpUrl(), record.authHeader(), record.authValue(),
                        record.toolsJson(), record.enabled(), record.capabilities(), false, "");
                legacy.serializedTransaction(() -> store.appendConnectionRevision(revision));
                count++;
            }
        }
        return count;
    }

    private static final class Catalog {
        final Map<StudioStore.Binding, ToolRevision> targets = new LinkedHashMap<>();
        final Set<String> stale = new HashSet<>();
        final Map<String, String> scopes = new HashMap<>();

        MigrationIssue problem(String id, StudioStore.Binding binding, String scope) {
            String source = binding.source();
            String ref = id + ":" + source + "/" + binding.name();
            if (stale.contains(source))
                return new MigrationIssue("stale_catalog", ref, "connection changed since catalog discovery");
            if (scopes.containsKey(source) && !scope.equals(scopes.get(source)))
                return new MigrationIssue("source_scope", ref, "connection scope differs from skill scope");
            if (binding.sourceRevision() <= 0)
                return new MigrationIssue("catalog_revision", ref, "invalid catalog revision");
            if (targets.containsKey(binding)) return null;
            var sameName = targets.keySet().stream().filter(b -> b.name().equals(binding.name())).toList();
            if (sameName.stream().anyMatch(b -> b.source().equals(source)))
                return new MigrationIssue("catalog_revision", ref, "missing catalog revision " + binding.sourceRevision());
            if (!sameName.isEmpty())
                return new MigrationIssue("changed_source", ref, "tool only present under a different source");
            return new MigrationIssue("dangling_reference", ref, "draft references a missing source or tool revision");
        }
    }

    private int copyTools(Catalog catalog) throws SQLException, IOException {
        int count = 0;
        record Row(SkillRecord source, long revision, String body) {}
        var rows = new ArrayList<Row>();
        try (var c = legacy.connect(); var st = c.createStatement();
             var r = st.executeQuery("SELECT source,revision,body,scope,configured_at=updated_at,skills.* FROM studio_catalog"
                     + " JOIN skills ON id=source ORDER BY source")) {
            while (r.next()) {
                String source = r.getString(1);
                if (!r.getBoolean(5) || r.getLong(2) <= 0) catalog.stale.add(source);
                else {
                    catalog.scopes.put(source, r.getString(4));
                    rows.add(new Row(SqliteSkillStore.map(r), r.getLong(2), r.getString(3)));
                }
            }
        }
        for (var row : rows) {
            var source = row.source();
            String connectionId = source.id();
            var connection = store.connection(connectionId);
            if (connection == null || !connection.scope().equals(catalog.scopes.get(connectionId))) continue;
            if (!connection.mcpUrl().equals(source.mcpUrl()) || !connection.authHeader().equals(source.authHeader())
                    || !connection.authValue().equals(source.authValue()) || !connection.toolsJson().equals(source.toolsJson())) {
                catalog.stale.add(connectionId);
                continue;
            }
            var selections = new LinkedHashMap<String, JsonNode>();
            try {
                var array = StudioStore.JSON.readTree(connection.toolsJson());
                if (array.isArray()) for (var item : array)
                    if (item.path("name").isTextual()) selections.put(item.path("name").asText(), item);
            } catch (IOException ignored) {}
            var tools = StudioStore.JSON.readValue(row.body(), ToolInfo[].class);
            if (tools == null) throw new IOException("invalid catalog for " + connectionId);
            for (var tool : tools) {
                if (tool == null || tool.name() == null || tool.name().isBlank())
                    throw new IOException("invalid tool for " + connectionId);
                var selected = selections.get(tool.name());
                boolean readOnly = selected != null && selected.path("readOnly").asBoolean(false);
                boolean parallelSafe = selected != null && selected.path("parallelSafe").asBoolean(false);
                boolean cacheSuccess = selected != null && selected.path("cacheSuccess").asBoolean(false);
                boolean approved = selected != null && selected.path("approvedOperation").asBoolean(false);
                JsonNode schema = StudioStore.JSON.valueToTree(tool.inputSchema() == null
                        ? Map.of("type", "object") : tool.inputSchema());
                var target = store.appendToolRevision(connectionId, tool.name(), tool.description(), schema,
                        readOnly, parallelSafe, cacheSuccess, approved, connection.revision(), "active");
                var binding = new StudioStore.Binding(connectionId, row.revision(), tool.name());
                if (catalog.targets.putIfAbsent(binding, target) != null)
                    throw new IOException("duplicate catalog tool: " + binding);
                count++;
            }
        }
        return count;
    }

    private int copySkills(Catalog catalog, Map<StudioStore.Draft, SkillRevision> snapshots) throws SQLException, IOException {
        Map<String, LinkedHashMap<StudioStore.Draft, StudioStore.Draft>> drafts = new LinkedHashMap<>();
        Map<String, Integer> draftRevisions = new LinkedHashMap<>();
        // Historical review snapshots first.
        try (var c = legacy.connect(); var st = c.createStatement();
             var r = st.executeQuery("SELECT rules FROM studio_reviews ORDER BY seq")) {
            while (r.next()) {
                var review = StudioStore.JSON.readValue(r.getString(1), StudioStore.Draft[].class);
                if (review == null) throw new IOException("invalid legacy review");
                for (var draft : review) {
                    validateSnapshot(draft);
                    drafts.computeIfAbsent(draft.id(), k -> new LinkedHashMap<>())
                            .merge(publication(draft), draft, (prior, current) ->
                                    prior.examples() == null || prior.examples().isEmpty() ? current : prior);
                }
            }
        }
        try (var c = legacy.connect(); var st = c.createStatement();
             var r = st.executeQuery("SELECT id,revision,body FROM studio_drafts ORDER BY id,revision DESC")) {
            while (r.next()) {
                var draft = StudioStore.JSON.readValue(r.getString(3), StudioStore.Draft.class);
                validateSnapshot(draft);
                if (!draft.id().equals(r.getString(1)) || r.getInt(2) != draft.revision())
                    throw new IOException("draft identity mismatch");
                var history = drafts.computeIfAbsent(draft.id(), k -> new LinkedHashMap<>());
                var key = publication(draft);
                if (draftRevisions.putIfAbsent(draft.id(), draft.revision()) == null) {
                    // Latest draft remains last, even after rolling back to an older review.
                    history.remove(key);
                    history.put(key, draft);
                } else if (history.containsKey(key)) {
                    history.put(key, draft);
                }
            }
        }
        int count = 0;
        for (var entry : drafts.entrySet()) {
            String id = entry.getKey();
            var items = new ArrayList<>(entry.getValue().values());
            int targetLatest = Math.max(1, draftRevisions.getOrDefault(id, items.size()));
            int next = 1;
            for (int i = 0; i < items.size(); i++) {
                var draft = items.get(i);
                boolean isLatest = i == items.size() - 1;
                int revision = isLatest ? Math.max(targetLatest, next) : next;
                var saved = toSkillRevision(draft, revision, catalog);
                store.insertSkillRevisionIfAbsent(saved);
                var actual = store.skill(id, revision);
                if (saved.equals(actual)) snapshots.put(publication(draft), actual);
                next = revision + 1;
                count++;
            }
        }
        return count;
    }

    private SkillRevision toSkillRevision(StudioStore.Draft draft, int revision, Catalog catalog) {
        String id = draft.id();
        var existing = store.skill(id, revision);
        var bindings = new ArrayList<ToolBinding>();
        var problems = new ArrayList<MigrationIssue>();
        String scope = existing != null && "chat".equals(existing.range()) ? "chat" : "llm";
        for (var binding : draft.bindings()) {
            var issue = catalog.problem(id, binding, scope);
            if (issue != null) problems.add(issue);
            // Invalid references retain their original number for repair, never for resolution.
            long target = issue == null ? catalog.targets.get(binding).revision() : binding.sourceRevision();
            bindings.add(new ToolBinding(binding.source(), binding.name(), target));
        }
        String range = inferRange(id, draft.name(), draft.instructions(), bindings);
        if (existing != null && existing.id().equals(id) && existing.revision() == revision && !existing.builtin()
                && existing.name().equals(draft.name()) && existing.instructions().equals(draft.instructions())
                && existing.bindings().equals(bindings) && existing.scope().equals(scope)
                && existing.bindingIssues().equals(problems) && SkillRouter.isSupportedRange(existing.range())
                && ("chat".equals(scope) || knownToolRanges(bindings).values().stream().allMatch(existing.range()::equals)))
            return existing;
        return new SkillRevision(id, revision, range, draft.name(), "", draft.instructions(), bindings,
                false, draft.examples(), "", problems);
    }

    private String inferRange(SkillRevision revision) {
        String explicit = SkillRouter.normalizeRange(revision.range());
        if (!explicit.isEmpty()) return explicit;
        return inferRange(revision.id(), revision.name(), revision.instructions(), revision.bindings());
    }

    private static final Map<String, String> TOOL_RANGES = Map.of(
            "get_current_datetime", "datetime", "maps_weather", "weather", "web_search", "news");

    private static Map<String, String> knownToolRanges(List<ToolBinding> bindings) {
        var tools = new TreeMap<String, String>();
        for (var binding : bindings) {
            String range = TOOL_RANGES.get(binding.toolName());
            if (range != null) tools.put(binding.toolName(), range);
        }
        return tools;
    }

    private String inferRange(String id, String name, String instructions, List<ToolBinding> bindings) {
        var ranges = new HashSet<>(knownToolRanges(bindings).values());
        if (ranges.isEmpty()) {
            String text = (id + " " + name + " " + instructions).toLowerCase(Locale.ROOT);
            if (text.contains("日期") || text.contains("星期") || text.contains("几号") || text.contains("datetime"))
                ranges.add("datetime");
            if (text.contains("带伞") || text.contains("天气") || text.contains("下雨")) ranges.add("weather");
            if (text.contains("新闻") || text.contains("简报")) ranges.add("news");
        }
        return ranges.size() == 1 ? ranges.iterator().next() : "";
    }

    private static void validateSnapshot(StudioStore.Draft draft) throws IOException {
        if (draft == null || draft.id() == null || draft.id().isBlank() || draft.revision() <= 0
                || draft.name() == null || draft.instructions() == null || draft.bindings() == null
                || draft.bindings().stream().anyMatch(Objects::isNull))
            throw new IOException("invalid legacy snapshot");
    }

    private static StudioStore.Draft publication(StudioStore.Draft draft) {
        // StudioRelease strips examples from review and active snapshots.
        return new StudioStore.Draft(draft.id(), draft.revision(), draft.name(), draft.instructions(),
                draft.bindings(), List.of());
    }

    private int copyPrompts() {
        int count = 0;
        if (store.promptRevisions("business").isEmpty()) {
            store.appendPromptRevision("business", legacy.getSetting("system_prompt").orElse(""), "migration", true);
            count++;
        }
        if (store.promptRevisions("chat").isEmpty()) {
            store.appendPromptRevision("chat", legacy.getSetting("chat_system_prompt").orElse(""), "migration", true);
            count++;
        }
        return count;
    }

    private List<StudioStore.Draft> legacyActiveRules(Set<MigrationIssue> issues) {
        var active = legacy.getSetting("studio_active");
        if (active.isEmpty()) return List.of();
        try {
            StudioStore.Draft[] rules = StudioStore.JSON.readerFor(StudioStore.Draft[].class)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(active.get());
            if (rules == null) throw new IOException("null active snapshot");
            for (var d : rules) validateSnapshot(d);
            return List.of(rules);
        } catch (IOException invalid) {
            issues.add(new MigrationIssue("unmappable_active_skill", "studio_active", "invalid active snapshot"));
            return List.of();
        }
    }

    private void detectStructuredIssues(Set<MigrationIssue> issues) {
        var toolOwners = new LinkedHashMap<String, List<String>>();
        var connections = store.connections();
        for (var connection : connections) {
            if (!connection.enabled()) continue;
            for (var tool : store.toolsForConnection(connection.id())) {
                if (!"active".equals(tool.status())) continue;
                toolOwners.computeIfAbsent(connection.scope() + "/" + tool.name(), k -> new ArrayList<>())
                        .add(connection.id());
            }
        }
        for (var entry : toolOwners.entrySet()) {
            if (entry.getValue().size() > 1) {
                issues.add(new MigrationIssue("duplicate_tool", entry.getKey(),
                        "same tool name from multiple sources cannot be disambiguated: " + entry.getValue()));
            }
        }
    }
}
