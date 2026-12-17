import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public class OllamaRawClient {


    public static void main(String[] args) throws IOException, InterruptedException {
        String endpoint = "http://127.0.0.1:11434/api/chat";
        String requestBody = """
                {
                    "model" : "llama3.2:3b",
                    "stream" : false,
                    "messages" : [
                        { "role": "user",
                          "content": "Explain proverbial office water-coolant in a short sentence." 
                        }
                    ]
                }
                """;


        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        long startNanos = System.nanoTime();
        HttpResponse<String> response = client.send(
                request,
                HttpResponse.BodyHandlers.ofString()
        );
        long elapsedTime = (System.nanoTime() - startNanos) / 1_000_000;

        System.out.println("Status: " + response.statusCode());
        System.out.println("Latency (ms): " + elapsedTime);
        System.out.println("Raw body: " + response.body());

    }
}

