import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.contracts.dialogue.TtsProvider;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.safety.ContentSafety;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.*;
import org.springframework.context.support.GenericApplicationContext;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/** Test-only initializer loaded from an external directory, never packaged in the services. */
public class HarnessInit implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    private final HttpClient client = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    private boolean blocked(String text) {
        try {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + System.getProperty("bench.port") + "/"))
                    .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(text))).build();
            var result = client.send(request,HttpResponse.BodyHandlers.ofByteArray());
            var flag = json.readTree(result.body()).path("blocked");
            if (result.statusCode()!=200 || !flag.isBoolean()) throw new IllegalStateException("bad review");
            return flag.asBoolean();
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    public void initialize(ConfigurableApplicationContext ctx) {
        var app = (GenericApplicationContext) ctx;
        if ("app".equals(System.getProperty("bench.role"))) {
            app.registerBean("localAnswer",LlmProvider.class,() -> (text,context) -> {
                String answer = "正在为您服务";
                boolean deny = blocked(text) || blocked(answer);
                return CompletableFuture.completedFuture(Reply.ofText(deny ? ContentSafety.REFUSAL : answer));
            }, bd -> bd.setPrimary(true));
        } else {
            app.registerBean("localAudio",TtsProvider.class,() -> (text,context) -> {
                boolean deny = blocked(text) || ContentSafety.REFUSAL.equals(text);
                return Reply.ofAudio("audio/wav",new byte[deny ? 1600 : 3200]);
            }, bd -> bd.setPrimary(true));
        }
    }
}
