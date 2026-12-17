import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class OllamaRawClient {

    private static final String DEFAULT_ENDPOINT = "http://127.0.0.1:11434/api/chat";
    private static final Path LOG_FILE = Path.of("a1.log");

    public static void main(String[] args) throws IOException, InterruptedException {
        String endpoint = args.length > 0 ? args[0] : DEFAULT_ENDPOINT;
        String prompt = "Explain token in a short sentence";

        String requestBody = """
                {
                    "model" : "llama3.2:3b",
                    "stream" : false,
                    "messages" : [
                        { "role": "user",  "content": "%s" }
                    ]
                }
                """.formatted(prompt);


        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(60))
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        long startNanos = System.nanoTime();
        HttpResponse<String> response = client.send(
                request,
                HttpResponse.BodyHandlers.ofString()
        );
        long latencyMs = (System.nanoTime() - startNanos) / 1_000_000;


        String body = response.body();
        String content = extractJsonString(body, "\"content\"\\s*:\\s*\"(.*?)\"");
        String doneReason = extractJsonString(body, "\"done_reason\"\\s*:\\s*\"(.*?)\"");
        String promptTokens = extractJsonNumber(body, "\"prompt_eval_count\"\\s*:\\s*(\\d+)");
        String evalTokens = extractJsonNumber(body, "\"eval_count\"\\s*:\\s*(\\d+)");
        String loadMs = nanosToMs(extractJsonNumber(body, "\"load_duration\"\\s*:\\s*(\\d+)"));

        String logLine = String.format(
                "%s | status=%d | latencyMs=%d | loadMs=%s | promptTokens=%s | evalTokens=%s | doneReason=%s | reply=%s%n",
                Instant.now(), response.statusCode(), latencyMs, loadMs, promptTokens, evalTokens, doneReason, content
        );

        System.out.println(logLine);
        appendLog(logLine);

    }

    private static void appendLog(String line) throws IOException {
        Files.writeString(
                LOG_FILE,
                line,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND
        );
    }


    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String extractJsonString(String json, String regex) {
        Matcher m = Pattern.compile(regex, Pattern.DOTALL).matcher(json);
        return m.find() ? m.group(1) : "<missing>";
    }

    private static String extractJsonNumber(String json, String regex) {
        Matcher m = Pattern.compile(regex).matcher(json);
        return m.find() ? m.group(1) : "<missing>";
    }

    private static String nanosToMs(String nanosStr) {
        try {
            long ns = Long.parseLong(nanosStr);
            return String.valueOf(ns / 1_000_000);
        } catch (NumberFormatException e) {
            return "<missing>";
        }
    }
}

