package com.autovoice.server.skillmanager;

import com.fasterxml.jackson.databind.JsonNode;
import com.autovoice.server.contracts.skill.EvaluationContract.*;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import okhttp3.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static com.autovoice.server.skillmanager.StudioStore.JSON;

@Component
final class StudioEvaluationClient {
    private final OkHttpClient http;
    private final String url;
    private final String token;
    private final ReadOnlyToolPolicy policy;

    @org.springframework.beans.factory.annotation.Autowired
    StudioEvaluationClient(@Value("${AUTOVOICE_EVALUATION_URL:}") String url,
            @Value("${AUTOVOICE_EVALUATION_TOKEN:}") String token,ReadOnlyToolPolicy policy) {
        this(url,token,policy,new OkHttpClient());
    }

    StudioEvaluationClient(String url,String token,ReadOnlyToolPolicy policy,OkHttpClient transport) {
        this.http=transport.newBuilder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).readTimeout(50,TimeUnit.SECONDS).callTimeout(55,TimeUnit.SECONDS).build();
        this.url=url;
        this.token=token;
        this.policy=policy;
    }

    boolean healthy(String expectedBuild) {
        if (url.isBlank() || token.isBlank()) return false;
        try {
            var request=new Request.Builder().url(url.replaceAll("/+$","")+"/api/internal/evaluations/health")
                    .header("Authorization","Bearer "+token).build();
            var call=http.newCall(request);
            call.timeout().timeout(3,TimeUnit.SECONDS);
            try (var response=call.execute()) {
                return response.isSuccessful() && response.body()!=null &&
                        expectedBuild.equals(JSON.readTree(response.body().byteStream()).path("buildSha").asText());
            }
        } catch (IOException | RuntimeException unavailable) { return false; }
    }

    Result<JsonNode> execute(String id,String variant,RuntimeManifest manifest,String prompt,
                   EvaluationSuiteStore.Case test,String mode) {
        return execute(id, variant, manifest, prompt, test, mode, 0);
    }

    Result<JsonNode> execute(String id,String variant,RuntimeManifest manifest,String prompt,
                   EvaluationSuiteStore.Case test,String mode,int trial) {
        try {
            if (url.isBlank() || token.isBlank()) return failed("failed","未配置隔离评测实例");
            boolean live = mode.equals("readonly");
            var forbidden = new HashSet<>(test.forbidden());
            if (test.assertions().path("noTools").asBoolean())
                manifest.sources().forEach(source -> source.tools().forEach(t -> forbidden.add(t.name())));
            test.assertions().path("calls").fields().forEachRemaining(e -> {
                if (e.getValue().asInt()==0) forbidden.add(e.getKey());
            });
            var run = new Run<JsonNode>(id,test.caseId(),variant,manifest,prompt,test.input(),test.context(),test.history(),
                    mode,live ? JSON.createArrayNode() : test.fixtures(),test.clock(),
                    mode.equals("replay") ? test.modelTurns() : JSON.createArrayNode(),forbidden,
                    live ? policy.open(id,manifest,forbidden) : Set.of(), trial);
            var request=new Request.Builder().url(url.replaceAll("/+$","")+"/api/internal/evaluations/run")
                    .header("Authorization","Bearer "+token)
                    .post(RequestBody.create(JSON.writeValueAsBytes(run),MediaType.get("application/json"))).build();
            try (var response=http.newCall(request).execute()) {
                if (response.isSuccessful() && response.body()!=null)
                    return Objects.requireNonNull(JSON.readValue(response.body().byteStream(), new com.fasterxml.jackson.core.type.TypeReference<Result<JsonNode>>() {}));
                return failed("failed","评测实例拒绝请求");
            }
        } catch(java.io.InterruptedIOException timeout) {
            return failed("timeout","隔离评测超时");
        } catch(IOException | RuntimeException ex) {
            return failed("failed","隔离评测中断");
        } finally {
            policy.close(id);
        }
    }

    private static Result<JsonNode> failed(String status,String reason) {
        return new Result<JsonNode>("",List.of(),List.of(),JSON.createObjectNode(),Map.of(),status,List.of(reason));
    }
}
