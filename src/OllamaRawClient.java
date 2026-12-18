import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 1 : Simple HTTP LLM call with connection timeout with response log
 * 2 : Added Model Response Extraction with file logging
 * 3:  Error classification and Retry with exponential backoff
 */
public class OllamaRawClient {

    private static final String DEFAULT_ENDPOINT = "http://127.0.0.1:11434/api/chat";
    private static final Path LOG_FILE = Path.of("a1.log");
    private static final int MAX_RETRIES = 3;
    private static final long  DELAY_MS = 400;

    public static void main(String[] args) throws Exception {

        boolean test429 = args.length > 0 && "--test-429".equals(args[0]);
        HttpServer mockServer = null;
        String endpoint = args.length > 0 && !test429 ? args[0] : DEFAULT_ENDPOINT;

        if (test429) {
            AtomicInteger hitCount = new AtomicInteger(0);
            mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            mockServer.createContext("/api/chat", exchange -> {
                int callNum = hitCount.incrementAndGet();
                byte[] payload = "{\"error\":\"rate limit exceeded\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(429, payload.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(payload);
                }
                System.out.println("[MockServer] Responded 429 on hit #" + callNum);
            });
            mockServer.start();
            endpoint = "http://127.0.0.1:" + mockServer.getAddress().getPort() + "/api/chat";
        }

        try {
            String prompt = "Explain token in a short sentence";
            String requestBody = """
                {
                    "model" : "llama3.2:3b",
                    "stream" : false,
                    "messages" : [
                        { "role": "user",  "content": "%s" }
                    ]
                }
                """.formatted(escapeJson(prompt));
            sendWithBoundedRetry(endpoint,requestBody);

        }finally {
            if (mockServer != null) {
                mockServer.stop(0);
            }

        }

    }

    private static void sendWithBoundedRetry(String endpoint, String requestBody) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        // Bounded Retry logic
        for(int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            long startNanos = System.nanoTime();
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint))
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(60))
                        .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                        .build();

                HttpResponse<String> response = client.send(
                        request,
                        HttpResponse.BodyHandlers.ofString()
                );
                long latencyMs = (System.nanoTime() - startNanos) / 1_000_000;
                int statusCode = response.statusCode();

                if(statusCode >= 200 && statusCode < 300) {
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
                    return;
                }
                String errLine = String.format(
                        "%s | attempt=%d | status=%d | latencyMs=%d | error=%s%n",
                        Instant.now(), attempt, statusCode, latencyMs, compact(response.body())
                );
                System.out.print(errLine);
                appendLog(errLine);

                // if retry is maxed out
                if (!isRetryableStatus(statusCode) || attempt == MAX_RETRIES) {
                    System.err.println("Stopping without further retry (status=" + statusCode + ", attemptsUsed=" + (attempt + 1) + ")");
                    return;
                }
                sleepWithBackoffAndJitter(attempt);

            } catch (HttpTimeoutException e) {
                long latencyMs = (System.nanoTime() - startNanos) / 1_000_000;
                logException(attempt, latencyMs, "TIMEOUT", e.getMessage());
                if (attempt == MAX_RETRIES) {
                    System.err.println("Stopping after max timeout retries (" + MAX_RETRIES + ")");
                    return;
                }
                sleepWithBackoffAndJitter(attempt);
            } catch (IOException e) {
                long latencyMs = (System.nanoTime() - startNanos) / 1_000_000;
                logException(attempt, latencyMs, "IO_ERROR", e.getMessage());
                if (attempt == MAX_RETRIES) {
                    System.err.println("Stopping after max I/O retries (" + MAX_RETRIES + ")");
                    return;
                }
                sleepWithBackoffAndJitter(attempt);
            }
        }
    }

    private static void sleepWithBackoffAndJitter(int attempt) throws InterruptedException {
        long expDelay = DELAY_MS * (1L << attempt);
        long jitterMs = ThreadLocalRandom.current().nextLong(0, 250);
        long sleepMs = expDelay + jitterMs;
        System.out.println("Backing off for " + sleepMs + " ms before retry #" + (attempt + 1));
        Thread.sleep(sleepMs);
    }

    private static boolean isRetryableStatus(int status) {
        return status == 429 || (status >= 500 && status <= 599);
    }

    private static String compact(String s) {
        if (s == null) return "<null>";
        return s.replaceAll("\\s+", " ").trim();
    }

    private static void logException(int attempt, long latencyMs, String kind, String message) throws IOException {
        String line = String.format(
                "%s | attempt=%d | kind=%s | latencyMs=%d | message=%s%n",
                Instant.now(), attempt, kind, latencyMs, compact(message)
        );
        System.out.print(line);
        appendLog(line);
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

