package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Unified Skill Platform V1 admin API. Admin session cookie required; gateway tokens never authorize writes. */
@RestController
@RequestMapping("/api/admin/platform")
public class SkillPlatformController {
    private final SkillPlatformService service;
    private final McpDiscoveryClient discovery;

    public SkillPlatformController(SkillPlatformService service) { this(service, new McpDiscoveryClient(5000)); }

    public SkillPlatformController(SkillPlatformService service, McpDiscoveryClient discovery) {
        this.service = service;
        this.discovery = discovery;
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, Object>> error(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(Map.of(
                "error", error.getReason() == null ? error.getStatusCode().toString() : error.getReason(),
                "status", error.getStatusCode().value()));
    }

    private static String actor(HttpServletRequest request) {
        String actor = request.getHeader("X-Skill-Actor");
        return actor == null || actor.isBlank() ? "admin" : actor.strip().substring(0, Math.min(64, actor.strip().length()));
    }

    private static String session(HttpServletRequest request) {
        if (request.getCookies() == null) return "";
        for (Cookie cookie : request.getCookies()) {
            if (AdminController.COOKIE_NAME.equals(cookie.getName()) && cookie.getValue() != null) {
                try {
                    byte[] digest = MessageDigest.getInstance("SHA-256").digest(cookie.getValue().getBytes(StandardCharsets.UTF_8));
                    return "sess-" + HexFormat.of().formatHex(digest).substring(0, 16);
                } catch (Exception e) { return ""; }
            }
        }
        return "";
    }

    @GetMapping("/workspace")
    public WorkspaceView workspace() { return service.workspace(); }

    @PostMapping("/migrate")
    public MigrationReport migrate() { return service.migrate(); }

    @GetMapping("/skills")
    public List<SkillSummary> skills() { return service.skillsForApi(); }

    @GetMapping("/skills/{id}")
    public SkillDetail skill(@PathVariable String id) { return service.skillDetail(id); }

    @PostMapping("/skills")
    public SkillDetail saveSkill(@RequestBody SkillInput input) { return service.saveSkill(input); }

    @PostMapping("/skills/{id}/duplicate")
    public SkillSummary duplicate(@PathVariable String id, @RequestBody Map<String, String> body) {
        return service.duplicateSkill(id, body.get("newId"));
    }

    @PostMapping("/skills/{id}/lifecycle")
    public LifecycleResult lifecycle(@PathVariable String id, @RequestBody LifecycleBody body,
                                     HttpServletRequest request) {
        return service.changeLifecycle(id, body.action(), body.confirmed(), actor(request), session(request));
    }

    public record LifecycleBody(String action, Boolean confirmed) {}

    @DeleteMapping("/skills/{id}/revisions/{revision}")
    public ResponseEntity<Void> deleteRevision(@PathVariable String id, @PathVariable int revision) {
        service.deleteRevision(id, revision);
        return ResponseEntity.ok().build();
    }

    @GetMapping("/connections")
    public List<ConnectionView> connections() { return service.connections(); }

    @PostMapping("/connections")
    public ConnectionView saveConnection(@RequestBody ConnectionInput input) { return service.saveConnection(input); }

    @GetMapping("/connections/{id}/impact")
    public List<Map<String, Object>> connectionImpact(@PathVariable String id) {
        return service.connectionImpact(id);
    }

    @PostMapping("/connections/{id}/discover")
    public List<ToolInfo> discover(@PathVariable String id, @RequestBody(required = false) JsonNode body) {
        var connection = service.store().connection(id);
        if (connection == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "连接不存在");
        if (connection.revoked()) throw SkillPlatformRules.conflict("已撤销连接不可发现工具");
        String mcpUrl = body != null && body.hasNonNull("mcpUrl") ? body.path("mcpUrl").asText() : connection.mcpUrl();
        String header = body != null && body.hasNonNull("authHeader") ? body.path("authHeader").asText() : connection.authHeader();
        String reference = body != null && body.hasNonNull("authValue") && !body.path("authValue").asText().isBlank()
                ? body.path("authValue").asText() : connection.authValue();
        mcpUrl = ConnectionSecrets.restore(mcpUrl, connection.mcpUrl());
        ConnectionSecrets.requireExplicitChange(mcpUrl, header, reference, connection.mcpUrl(),
                connection.authHeader(), connection.authValue());
        ConnectionSecrets.validate(mcpUrl, header, reference);
        if (ConnectionSecrets.previouslyRevoked(service.store(), id, mcpUrl, reference))
            throw SkillPlatformRules.conflict("已撤销凭据不可发现工具");
        String secret = "";
        if (header != null && !header.isBlank()) {
            var resolved = new com.autovoice.server.contracts.secret.SecretResolver(System::getenv).resolve(reference);
            if (resolved.failed()) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "凭据引用无法解析");
            secret = resolved.value();
        }
        try {
            return discovery.discover(mcpUrl, header == null ? "" : header, secret);
        } catch (java.io.IOException | RuntimeException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "无法发现 MCP 工具，请检查服务连接");
        }
    }

    @PostMapping("/connections/{id}/import-tools")
    public ImportResult importTools(@PathVariable String id, @RequestBody JsonNode body) {
        JsonNode toolsNode = body.isArray() ? body : body.path("tools");
        if (!toolsNode.isArray()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少工具清单");
        try {
            var tools = SkillPlatformModel.JSON.readValue(SkillPlatformModel.JSON.treeAsTokens(toolsNode),
                    new com.fasterxml.jackson.core.type.TypeReference<List<ToolInfo>>() {});
            return service.importTools(id, tools);
        } catch (java.io.IOException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "工具清单格式无效"); }
    }

    /** Creates a draft only. A new evaluated and confirmed release must select it before dispatch. */
    @PostMapping("/connections/{id}/rotate")
    public ConnectionView rotate(@PathVariable String id, @RequestBody ConnectionInput input,
                                 HttpServletRequest request) {
        return service.rotateCredential(id, input, actor(request), session(request));
    }

    @PostMapping("/connections/{id}/revoke")
    public ConnectionView revoke(@PathVariable String id, HttpServletRequest request) {
        return service.revokeCredential(id, actor(request), session(request));
    }

    @GetMapping("/tools")
    public List<ToolView> tools() { return service.toolViews(); }

    @GetMapping("/tools/{connectionId}/{name}/revisions")
    public List<ToolRevision> toolRevisions(@PathVariable String connectionId, @PathVariable String name) {
        return service.toolRevisions(connectionId, name);
    }

    @GetMapping("/prompts/{scope}")
    public PromptState prompt(@PathVariable String scope) { return service.promptState(scope); }

    @PostMapping("/prompts/{scope}")
    public PromptState savePrompt(@PathVariable String scope, @RequestBody PromptBody body,
                                  HttpServletRequest request) {
        return service.savePrompt(scope, body.value(), body.baseRevision(), actor(request));
    }
    public record PromptBody(String value, Integer baseRevision) {}

    @GetMapping("/cases")
    public List<CaseRevision> cases() { return service.cases(); }

    @GetMapping("/cases/{id}/history")
    public List<CaseRevision> caseHistory(@PathVariable String id) { return service.caseHistory(id); }

    @PostMapping("/cases")
    public CaseRevision saveCase(@RequestBody CaseInput input) { return service.saveCase(input); }

    @PostMapping("/cases/import")
    public CaseImportResult importCases(@RequestBody JsonNode body) {
        JsonNode array = body.isArray() ? body : body.path("cases");
        if (!array.isArray()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少用例数组");
        try {
            var inputs = SkillPlatformModel.JSON.readValue(SkillPlatformModel.JSON.treeAsTokens(array),
                    new com.fasterxml.jackson.core.type.TypeReference<List<CaseInput>>() {});
            return service.importCases(inputs);
        } catch (java.io.IOException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "用例格式无效"); }
    }

    @PostMapping("/cases/{id}/archive")
    public CaseRevision archive(@PathVariable String id) { return service.archiveCase(id, true); }

    @PostMapping("/cases/{id}/restore")
    public CaseRevision restoreCase(@PathVariable String id) { return service.archiveCase(id, false); }

    record TrialRequest(int revision, String input) {}

    @PostMapping("/skills/{id}/trial")
    public StudioRunner.Result trial(@PathVariable String id, @RequestBody TrialRequest request) {
        return service.evaluation().trial(id, request.revision(), request.input());
    }

    @PostMapping("/preview")
    public PreviewResult preview(@RequestBody PreviewRequest request) { return service.preview(request); }

    @PostMapping("/preview/chat")
    public PreviewResult previewChat(@RequestBody PreviewRequest request) { return service.previewChat(request); }

    @GetMapping("/candidates")
    public List<CandidateView> candidates() { return service.candidates(); }

    @PostMapping("/candidates")
    public CandidateView createCandidate(@RequestBody ChangeRequest request) { return service.createCandidate(request); }

    @GetMapping("/candidates/{hash}")
    public CandidateView candidate(@PathVariable String hash) { return service.candidateView(hash); }

    @GetMapping("/candidates/{hash}/readiness")
    public Readiness readiness(@PathVariable String hash) { return service.readiness(hash); }

    @GetMapping("/candidates/{hash}/summary")
    public Summary summaryForCandidate(@PathVariable String hash) {
        var candidate = service.store().candidate(hash);
        if (candidate == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "候选不存在");
        var readiness = service.readiness(hash);
        if (readiness.taskId() == null) throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "尚无冻结任务");
        return service.taskSummary(readiness.taskId());
    }

    @PostMapping("/candidates/{hash}/validate-chat")
    public ChatValidation validateChat(@PathVariable String hash) { return service.validateChat(hash); }

    @PostMapping("/candidates/{hash}/confirm")
    public ReleaseView confirm(@PathVariable String hash, @RequestBody ConfirmRequest request,
                               HttpServletRequest requestHttp) {
        var merged = new ConfirmRequest(request.confirmed(), request.reason(), request.idempotencyKey(),
                request.actor() == null ? actor(requestHttp) : request.actor(),
                request.sessionId() == null ? session(requestHttp) : request.sessionId(),
                request.targetIds());
        return service.confirmCandidate(hash, merged);
    }

    @GetMapping("/tasks")
    public List<TaskView> tasks() { return service.store().tasks(); }

    @PostMapping("/tasks")
    public TaskView createTask(@RequestBody TaskRequest request,
                               @RequestParam(defaultValue = "true") boolean autoRun) {
        var task = service.createTask(request);
        if (autoRun) service.runTaskAsync(task.taskId());
        return service.store().task(task.taskId());
    }

    @GetMapping("/tasks/{id}")
    public TaskView task(@PathVariable String id) {
        var task = service.store().task(id);
        if (task == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "任务不存在");
        return task;
    }

    @PostMapping("/tasks/{id}/run")
    public TaskView runTask(@PathVariable String id) { return service.runTaskNow(id); }

    @PostMapping("/tasks/{id}/cancel")
    public TaskView cancelTask(@PathVariable String id) { return service.cancelTask(id); }

    @PostMapping("/tasks/{id}/derive")
    public TaskView deriveTask(@PathVariable String id) { return service.deriveFailedTask(id); }

    @GetMapping("/tasks/{id}/summary")
    public Summary taskSummary(@PathVariable String id) { return service.taskSummary(id); }

    @GetMapping("/releases")
    public List<ReleaseView> releases() { return service.releases(); }

    @GetMapping("/releases/{seq}")
    public ReleaseView release(@PathVariable long seq) { return service.release(seq); }

    @PostMapping("/releases/{seq}/confirm-build/{build:[a-fA-F0-9]{40}|[a-fA-F0-9]{64}}")
    public ReleaseView confirmBuild(@PathVariable long seq, @PathVariable String build, HttpServletRequest request) {
        return service.confirmBuild(seq, build, actor(request), session(request));
    }

    @PostMapping("/releases/{seq}/refresh")
    public ReleaseView refreshReceipts(@PathVariable long seq) { return service.refreshReceipts(seq); }

    @PostMapping("/releases/{seq}/retry")
    public ReleaseView retry(@PathVariable long seq) { return service.retryRelease(seq); }

    @PostMapping("/releases/{seq}/recover")
    public ReleaseView recover(@PathVariable long seq, @RequestBody RecoverRequest request,
                               HttpServletRequest requestHttp) {
        var merged = new RecoverRequest(request.confirmed(), request.reason(),
                request.actor() == null ? actor(requestHttp) : request.actor(),
                request.sessionId() == null ? session(requestHttp) : request.sessionId());
        return service.recoverRelease(seq, merged);
    }

    @PostMapping("/releases/{seq}/rollback-candidate")
    public CandidateView rollbackCandidate(@PathVariable long seq) {
        return service.createRollbackCandidate(seq);
    }
}
