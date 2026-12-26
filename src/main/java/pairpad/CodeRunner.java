package pairpad;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Sends code to a Piston server (github.com/engineer-man/piston), which runs it in a sandbox.
 * PairPad never runs people's code on its own machine.
 */
public class CodeRunner {
    private static final int MAX_OUTPUT = 20_000;

    private final String url;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public CodeRunner(String url) {
        this.url = url;
    }

    public String run(String language, String code, String stdin) throws InterruptedException {
        if (url.isBlank()) {
            throw new ApiException(503, "Running code is not set up on this server.");
        }
        String body = Json.write(Map.of("language", language, "version", "*",
                "files", List.of(Map.of("content", code)), "stdin", stdin));
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new ApiException(502, "The code runner refused the request.");
            }
            return readOutput(Json.parse(response.body()));
        } catch (IOException e) {
            throw new ApiException(502, "The code runner did not answer.");
        }
    }

    /** If compiling failed, show that; otherwise show what the program printed. */
    private static String readOutput(JsonNode result) {
        JsonNode compile = result.path("compile");
        JsonNode stage = compile.path("code").asInt(0) != 0 ? compile : result.path("run");
        String output = stage.path("output").asText("");
        if (output.length() > MAX_OUTPUT) {
            output = output.substring(0, MAX_OUTPUT) + "\n... output cut ...";
        }
        return output.isEmpty() ? "(finished with no output)" : output;
    }
}
