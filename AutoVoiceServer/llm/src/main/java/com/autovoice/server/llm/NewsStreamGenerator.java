package com.autovoice.server.llm;

import com.autovoice.server.contracts.AttemptTicket;
import java.io.BufferedReader;
import java.io.IOException;
import java.util.function.Consumer;
import com.autovoice.server.llm.ModelTransport.Call;

final class NewsStreamGenerator {
    static void generate(Call call, Consumer<String> out) throws IOException {
        generate(call, out, AttemptTicket.FREE);
    }

    static void generate(Call call, Consumer<String> out, AttemptTicket ticket) throws IOException {
        var receipt = new DeepSeekPricing.StreamReceipt();
        boolean visible = false;
        try (var response = call.execute()) {
            if (!response.isSuccessful()) throw new IOException("news HTTP failure");
            var reader = new BufferedReader(response.stream());
            String line;
            while ((line = reader.readLine()) != null) {
                if (call.isCanceled()) throw new java.util.concurrent.CancellationException();
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).strip();
                if ("[DONE]".equals(data)) {
                    if (!visible) throw new IOException("empty news");
                    receipt.complete(ticket);
                    return;
                }
                var frame = receipt.read(data);
                if (frame == null) continue;
                if (frame.refused() || !frame.validDelta() || !java.util.Set.of("", "stop").contains(frame.finish()))
                    throw new IOException("unexpected news frame");
                String text = frame.content();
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
