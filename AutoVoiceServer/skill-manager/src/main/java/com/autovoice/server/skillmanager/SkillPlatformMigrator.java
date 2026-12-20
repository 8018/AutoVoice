package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformModel.*;

import com.autovoice.server.contracts.RuntimeManifest;
import com.autovoice.server.contracts.SkillRouter;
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
        var existing = store.migrationReport();
        if (existing != null && existing.switchAllowed()
                && !store.setting("platform_active_manifest", "").isBlank()) {
            // Repeat migration adds only previously unseen legacy rows (for example built-in
            // seeders that ran after startup); it never rewrites the active baseline.
            try {
                copyConnections();
                copyTools();
                copySkills();
                copyPrompts();
            } catch (SQLException | IOException ignored) {
                // Keep the verified active baseline even if a sync read fails.
            }
            return existing;
        }
        int[] counts = new int[4];
        try {
            counts[0] = copyConnections();
            counts[1] = copyTools();
            counts[2] = copySkills();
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
        var activeDrafts = legacyActiveRules();
        List<String> activeIds = new ArrayList<>();
        var activeIssues = new ArrayList<MigrationIssue>();
        for (var draft : activeDrafts) {
            var latest = store.latestSkill(draft.id());
            if (latest == null) {
                activeIssues.add(new MigrationIssue("unmappable_active_skill", draft.id(),
                        "legacy active rule has no migrated skill revision"));
                continue;
            }
            String range = inferRange(latest);
            if (!SkillRouter.isSupportedRange(range)) {
                var tools = knownToolRanges(latest.bindings());
                String reason = new HashSet<>(tools.values()).size() > 1
                        ? "conflicting tool ranges: " + tools
                        : "legacy active skill has no unambiguous business range; assign a range before switching";
                activeIssues.add(new MigrationIssue("unmappable_active_skill", draft.id(), reason));
                continue;
            }
            activeIds.add(draft.id());
        }
        if (activeIds.size() != new HashSet<>(activeIds).size()) {
            activeIssues.add(new MigrationIssue("duplicate_active_rule", "studio_active",
                    "legacy active rules contain duplicate skill ids"));
        }
        issues.addAll(activeIssues);
        boolean switchAllowed = issues.isEmpty() && activeIssues.isEmpty();
        String initialHash = "";
        if (switchAllowed) {
            ObjectNode changes = JSON.createObjectNode();
            changes.put("initial", true);
            var connections = changes.putArray("connections");
            for (var connection : store.connections()) connections.add(connection.id());
            changes.putArray("prompts").add("business").add("chat");
            var skills = changes.putArray("skills");
            for (String id : activeIds) skills.addObject().put("id", id);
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
                store.appendConnectionRevision(revision);
                count++;
            }
        }
        return count;
    }

    private int copyTools() throws SQLException, IOException {
        int count = 0;
        Map<String, Map<String, JsonNode>> selections = new HashMap<>();
        try (var c = legacy.connect(); var st = c.createStatement();
             var r = st.executeQuery("SELECT id,tools_json FROM skills")) {
            while (r.next()) {
                var map = new LinkedHashMap<String, JsonNode>();
                try {
                    var array = StudioStore.JSON.readTree(Objects.toString(r.getString(2), "[]"));
                    if (array.isArray()) for (var item : array)
                        if (item.path("name").isTextual()) map.put(item.path("name").asText(), item);
                } catch (IOException ignored) {}
                selections.put(r.getString(1), map);
            }
        }
        var catalog = new ArrayList<Object[]>();
        try (var c = legacy.connect(); var st = c.createStatement();
             var r = st.executeQuery("SELECT source,body FROM studio_catalog ORDER BY source")) {
            while (r.next()) catalog.add(new Object[]{r.getString(1), r.getString(2)});
        }
        for (var entry : catalog) {
            String connectionId = (String) entry[0];
            var connection = store.connection(connectionId);
            if (connection == null) continue;
            var tools = StudioStore.JSON.readValue((String) entry[1], ToolInfo[].class);
            for (var tool : tools) {
                var selected = selections.getOrDefault(connectionId, Map.of()).get(tool.name());
                boolean readOnly = selected != null && selected.path("readOnly").asBoolean(false);
                boolean parallelSafe = selected != null && selected.path("parallelSafe").asBoolean(false);
                boolean cacheSuccess = selected != null && selected.path("cacheSuccess").asBoolean(false);
                boolean approved = selected != null && selected.path("approvedOperation").asBoolean(false);
                if (selected == null && isEmptySelection(connection.toolsJson())) {
                    readOnly = false;
                }
                JsonNode schema = StudioStore.JSON.valueToTree(tool.inputSchema() == null
                        ? Map.of("type", "object") : tool.inputSchema());
                store.appendToolRevision(connectionId, tool.name(), tool.description(), schema,
                        readOnly, parallelSafe, cacheSuccess, approved, connection.revision(), "active");
                count++;
            }
        }
        return count;
    }

    private static boolean isEmptySelection(String json) {
        return json == null || json.isBlank() || json.matches("\\s*\\[\\s*]\\s*");
    }

    private int copySkills() throws SQLException, IOException {
        Map<String, LinkedHashMap<String, StudioStore.Draft>> drafts = new LinkedHashMap<>();
        Map<String, Integer> draftRevisions = new LinkedHashMap<>();
        // Historical review snapshots first.
        try (var c = legacy.connect(); var st = c.createStatement();
             var r = st.executeQuery("SELECT rules FROM studio_reviews ORDER BY seq")) {
            while (r.next()) {
                for (var draft : StudioStore.JSON.readValue(r.getString(1), StudioStore.Draft[].class)) {
                    drafts.computeIfAbsent(draft.id(), k -> new LinkedHashMap<>())
                            .putIfAbsent(draftContentKey(draft), draft);
                }
            }
        } catch (SQLException ignored) {}
        try (var c = legacy.connect(); var st = c.createStatement();
             var r = st.executeQuery("SELECT body FROM studio_drafts d WHERE revision=(SELECT MAX(revision) FROM studio_drafts WHERE id=d.id) ORDER BY id")) {
            while (r.next()) {
                var draft = StudioStore.JSON.readValue(r.getString(1), StudioStore.Draft.class);
                drafts.computeIfAbsent(draft.id(), k -> new LinkedHashMap<>())
                        .putIfAbsent(draftContentKey(draft), draft);
                draftRevisions.put(draft.id(), draft.revision());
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
                var saved = toSkillRevision(draft, id, revision);
                store.insertSkillRevisionIfAbsent(saved);
                next = revision + 1;
                count++;
            }
        }
        return count;
    }

    private SkillRevision toSkillRevision(StudioStore.Draft draft, String id, int revision) {
        var bindings = new ArrayList<ToolBinding>();
        for (var binding : draft.bindings()) {
            int toolRevision = 1;
            var tools = store.toolsForConnection(binding.source());
            var tool = tools.stream().filter(t -> t.name().equals(binding.name())).findFirst().orElse(null);
            if (tool != null) toolRevision = tool.revision();
            bindings.add(new ToolBinding(binding.source(), binding.name(), toolRevision));
        }
        var revisionBody = new SkillRevision(id, revision, inferRange(id, draft.name(), draft.instructions(), bindings),
                draft.name(), "", draft.instructions(), bindings, false, draft.examples(), "");
        return revisionBody;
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

    private static String draftContentKey(StudioStore.Draft draft) {
        return canonical(draft);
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

    private List<StudioStore.Draft> legacyActiveRules() {
        var active = legacy.getSetting("studio_active");
        if (active.isEmpty()) return List.of();
        try {
            return List.of(StudioStore.JSON.readValue(active.get(), StudioStore.Draft[].class));
        } catch (IOException invalid) {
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
        for (var skill : store.latestSkills()) {
            for (var binding : skill.bindings()) {
                var tool = store.tool(binding.sourceId(), binding.toolName(), (int) binding.toolRevision());
                if (tool == null || store.connection(binding.sourceId()) == null) {
                    issues.add(new MigrationIssue("dangling_reference", skill.id() + ":" + binding.key(),
                            "draft references a missing source or tool revision"));
                }
            }
        }
    }

}
