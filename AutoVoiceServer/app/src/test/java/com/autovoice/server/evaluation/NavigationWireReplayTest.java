package com.autovoice.server.evaluation;

import com.autovoice.server.gateway.GatewayCodec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.StandardOpenOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Capture the final websocket text, never reconstructed model output. Device results are checked separately. */
class NavigationWireReplayTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path temporary;

    @TestFactory List<DynamicTest> gatewayInputs() throws Exception {
        Path shared = Path.of("../../shared/navigation-replay-cases.json");
        // Isolated test worktrees can consume the parallel index before the integration commit.
        if (!Files.isRegularFile(shared) && System.getenv("NAV_REPLAY_CASES") != null)
            shared = Path.of(System.getenv("NAV_REPLAY_CASES"));
        var index = JSON.readTree(Files.readAllBytes(shared));
        var directory = Path.of(System.getenv().getOrDefault("NAV_REPLAY_DIR",temporary.toString()));
        String backend = System.getenv("AUTOVOICE_SPEECH_BACKEND");
        var cases = new LinkedHashMap<String,JsonNode>();
        for (var row : index.required("cases")) {
            String key = key(row);
            assertNull(cases.put(key,row),"duplicate expected case " + key);
        }
        assertEquals(82,cases.size(),"review the frozen acceptance index");
        String commit = head();
        String casesSha256 = digest(JSON.writeValueAsBytes(index));
        List<DynamicTest> tests = new ArrayList<>();
        for (String key : cases.keySet()) {
            var row = cases.get(key);
            if (backend != null && !backend.isBlank() && !row.required("backend").asText().equals(backend)) continue;
            tests.add(DynamicTest.dynamicTest(key,() -> {
                var target = directory.resolve(key);
                var captured = new NavigationReplayCapture(row.required("backend").asText(),
                        row.required("caseId").asText(),row.required("variant").asText()).capture();
                export(target,row,commit,index.required("policy").asText(),casesSha256,captured);
                verify(target,row,commit,casesSha256);
            }));
            // Reuse the frozen Classic expectations without changing the exported device corpus.
            if ("classic".equals(row.required("backend").asText())) {
                tests.add(DynamicTest.dynamicTest("chat-enabled/" + key, () -> {
                    var target = temporary.resolve("chat-enabled").resolve(key);
                    var captured = new NavigationReplayCapture("classic", row.required("caseId").asText(),
                            row.required("variant").asText(), true).capture();
                    export(target, row, commit, index.required("policy").asText(), casesSha256, captured);
                    verify(target, row, commit, casesSha256);
                }));
            }
        }
        assertFalse(tests.isEmpty(),"backend has no gateway inputs");
        return tests;
    }

    private static String key(JsonNode row) {
        String key = row.required("backend").asText()+"/"+row.required("caseId").asText()+"/"+row.required("variant").asText();
        assertTrue(key.matches("(classic|omni)/[A-Z][0-9]{2}(?:-[A-Z])?/[a-z0-9-]+"),"invalid case key");
        return key;
    }

    private static String head() throws Exception {
        Process git = new ProcessBuilder("git","rev-parse","HEAD").start();
        String sha = new String(git.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8).strip();
        assertEquals(0,git.waitFor());
        assertTrue(sha.matches("[0-9a-f]{40}"));
        return sha;
    }

    private static String digest(Path path) throws Exception {
        return digest(Files.readAllBytes(path));
    }

    private static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void export(Path target, JsonNode expected, String commit, String policy,
                               String casesSha256, NavigationReplayCapture.Result captured) throws Exception {
        Files.createDirectories(target.getParent());
        Files.createDirectory(target);
        String raw = captured.frame() + "\n";
        if (captured.continuation()!=null) raw += captured.continuation()+"\n";
        Path frames = Files.writeString(target.resolve("frames.jsonl"),raw,StandardOpenOption.CREATE_NEW);
        Path assertions = Files.write(target.resolve("expected.json"),JSON.writeValueAsBytes(expected),StandardOpenOption.CREATE_NEW);
        var manifest = JSON.createObjectNode().put("commit",commit).put("protocol",captured.protocol())
                .put("casesSha256",casesSha256).put("policy",policy).put("framesSha256",digest(frames)).put("expectedSha256",digest(assertions));
        for (String key : List.of("backend","caseId","variant")) manifest.set(key,expected.required(key));
        manifest.set("sourceCalls",JSON.valueToTree(captured.sourceCalls()));
        if (captured.rejected()!=null) manifest.put("refusal",captured.rejected());
        if (!captured.additionalSourceCalls().isEmpty())
            manifest.set("additionalSourceCalls",JSON.valueToTree(captured.additionalSourceCalls()));
        Files.write(target.resolve("manifest.json"),JSON.writeValueAsBytes(manifest),StandardOpenOption.CREATE_NEW);
    }

    private static void verify(Path target, JsonNode expected, String commit, String casesSha256) throws Exception {
        Path frames = target.resolve("frames.jsonl");
        Path assertions = target.resolve("expected.json");
        Path manifest = target.resolve("manifest.json");
        assertTrue(Files.isRegularFile(frames),"missing final gateway frame");
        var lines = Files.readAllLines(frames);
        boolean refine = expected.required("caseId").asText().equals("G05-M");
        boolean revalidate = expected.required("caseId").asText().equals("A05");
        assertEquals(refine || revalidate ? 2 : 1,lines.size(),"missing or duplicate final frame");
        if (lines.size() == 2) {
            GatewayCodec.decode(lines.getLast());
            assertEquals("navigation_query_result",JSON.readTree(lines.getLast()).required("type").asText());
        }
        GatewayCodec.decode(lines.getFirst());
        var wire = JSON.readTree(lines.getFirst());
        assertEquals(expected.required("frame").asText(),wire.required("type").asText());
        var payload = wire.required("payload");
        assertFalse(payload.has("intent") || payload.has("actionId") || payload.has("dialogue"));
        if (expected.required("purpose").isNull()) {
            assertEquals("text",payload.path("kind").asText());
            assertFalse(payload.has("navigationProposal"));
        } else {
            var proposal = payload.required("navigationProposal");
            assertEquals(expected.required("purpose"),proposal.required("purpose"));
            assertEquals(expected.required("requirements"),proposal.required("requirements"));
            assertEquals(expected.required("stops").asInt(),proposal.required("stops").size());
            assertFalse(payload.has("speakText") || payload.has("dataBase64"));
        }
        assertEquals(expected,JSON.readTree(Files.readAllBytes(assertions)));
        var actual = JSON.readTree(Files.readAllBytes(manifest));
        assertEquals(key(expected),key(actual));
        boolean legacy = "omni".equals(expected.required("backend").asText())
                || Set.of("disabled","legacy-server","legacy-client").contains(expected.required("variant").asText());
        assertEquals(legacy ? "legacy" : "navigation_proposal_v1",
                actual.required("protocol").asText());
        assertEquals(expected.required("sourceCalls"),actual.required("sourceCalls"));
        if (refine) assertEquals(JSON.valueToTree(Map.of("maps_text_search",1)),actual.required("additionalSourceCalls"));
        else assertFalse(actual.has("additionalSourceCalls"));
        assertEquals(commit,actual.required("commit").asText());
        assertEquals(casesSha256,actual.required("casesSha256").asText());
        assertEquals(digest(frames),actual.required("framesSha256").asText());
        assertEquals(digest(assertions),actual.required("expectedSha256").asText());
    }
}
