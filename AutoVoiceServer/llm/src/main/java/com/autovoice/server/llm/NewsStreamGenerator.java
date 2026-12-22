package com.autovoice.server.llm;

import com.autovoice.server.contracts.invite.CostTicket;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.util.function.Consumer;
import okhttp3.Call;

final class NewsStreamGenerator {
    private static final ObjectMapper JSON = new ObjectMapper();

    static void generate(Call call, Consumer<String> out) throws IOException {
        generate(call, out, CostTicket.FREE);
    }

    static void generate(Call call, Consumer<String> out, CostTicket ticket) throws IOException {
        var receipt = new DeepSeekPricing.StreamReceipt();
        boolean visible = false;
        try (var response = call.execute()) {
            if (!response.isSuccessful() || response.body() == null) throw new IOException("news HTTP failure");
            var reader = new BufferedReader(response.body().charStream());
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).strip();
                if ("[DONE]".equals(data)) {
                    if (!visible) throw new IOException("empty news");
                    receipt.complete(ticket);
                    return;
                }
                var chunk = JSON.readTree(data);
                if (receipt.observe(chunk)) continue;
                var choice = chunk.path("choices").path(0);
                var delta = choice.path("delta");
                if (!delta.isObject() || delta.hasNonNull("tool_calls") || delta.hasNonNull("function_call")
                        || !java.util.Set.of("", "stop").contains(choice.path("finish_reason").asText("")))
                    throw new IOException("unexpected news frame");
                String text = delta.path("content").asText("");
                if (!text.isBlank()) visible = true;
                if (!text.isEmpty()) out.accept(text);
            }
            throw new IOException("incomplete news stream");
        } catch (java.util.concurrent.CancellationException cancelled) {
            if (com.autovoice.server.contracts.StageGate.Revoked.find(cancelled) != null)
                throw new com.autovoice.server.contracts.StageGate.Revoked();
            throw new java.util.concurrent.CancellationException();
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            throw new IOException("deepseek news invalid_json");
        } catch (IOException | RuntimeException failure) {
            throw new IOException("deepseek news stream_failed");
        }
    }
}
