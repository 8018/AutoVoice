import com.autovoice.server.safety.SafetyEngine;
import com.autovoice.server.safety.SafetyPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;

/** Aligned boolean decisions for replay, without persisting any input text in the result. */
class GateReplay {
    public static void main(String[] args) throws Exception {
        var engine = new SafetyEngine(SafetyPolicy.defaults());
        try (var input = Files.newBufferedReader(Path.of(args[0]), StandardCharsets.UTF_8);
             var output = Files.newBufferedWriter(Path.of(args[1]), StandardCharsets.UTF_8)) {
            for (String row; (row = input.readLine()) != null;) {
                var fields = row.split("\t", 2);
                if (fields.length != 2) throw new IllegalArgumentException("expected label and text");
                output.write(engine.review(fields[1]).blocked() ? "1" : "0");
                output.newLine();
            }
        }
    }
}
