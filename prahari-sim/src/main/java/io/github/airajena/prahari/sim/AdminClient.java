package io.github.airajena.prahari.sim;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/** Calls Prahari's admin API (05 §3). */
final class AdminClient implements AutoCloseable {

    private final HttpClient http = HttpClient.newHttpClient();
    private final URI admin;
    private final String apiKey;

    AdminClient(URI admin, String apiKey) {
        this.admin = admin;
        this.apiKey = apiKey;
    }

    /**
     * @param json the body, or empty for none
     * @throws IOException if the answer is not a success, nor {@code tolerated}
     */
    HttpResponse<String> post(String path, String json, int tolerated) throws IOException, InterruptedException {
        HttpResponse<String> answer = http.send(
                HttpRequest.newBuilder(admin.resolve(path))
                        .header("X-Api-Key", apiKey)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (answer.statusCode() / 100 != 2 && answer.statusCode() != tolerated) {
            throw new IOException("Prahari answered " + answer.statusCode() + " to " + path + ": " + answer.body());
        }
        return answer;
    }

    String post(String path, String json) throws IOException, InterruptedException {
        return post(path, json, 200).body();
    }

    @Override
    public void close() {
        http.close();
    }
}
