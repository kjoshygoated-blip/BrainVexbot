package dev.kartik.vexbrain;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Tiny client for the Google AI Studio (Gemini) REST API. */
public final class GeminiClient {
    private static final Gson GSON = new Gson();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /** role is "user" or "model" */
    public record Turn(String role, String text) {}

    private GeminiClient() {}

    public static CompletableFuture<String> ask(String apiKey, String model, String system, List<Turn> turns) {
        JsonObject body = new JsonObject();

        JsonObject sys = new JsonObject();
        JsonArray sysParts = new JsonArray();
        JsonObject sysText = new JsonObject();
        sysText.addProperty("text", system);
        sysParts.add(sysText);
        sys.add("parts", sysParts);
        body.add("systemInstruction", sys);

        JsonArray contents = new JsonArray();
        for (Turn t : turns) {
            JsonObject c = new JsonObject();
            c.addProperty("role", t.role());
            JsonArray parts = new JsonArray();
            JsonObject part = new JsonObject();
            part.addProperty("text", t.text());
            parts.add(part);
            c.add("parts", parts);
            contents.add(c);
        }
        body.add("contents", contents);

        JsonObject gen = new JsonObject();
        gen.addProperty("responseMimeType", "application/json");
        gen.addProperty("temperature", 0.4);
        body.add("generationConfig", gen);

        HttpRequest req = HttpRequest.newBuilder(URI.create(
                        "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent"))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)))
                .build();

        return HTTP.sendAsync(req, HttpResponse.BodyHandlers.ofString()).thenApply(resp -> {
            if (resp.statusCode() != 200) {
                throw new RuntimeException("Gemini error " + resp.statusCode() + ": " + shorten(resp.body()));
            }
            JsonObject root = JsonParser.parseString(resp.body()).getAsJsonObject();
            JsonArray cands = root.getAsJsonArray("candidates");
            if (cands == null || cands.size() == 0) {
                throw new RuntimeException("Gemini gave no answer (it may have been blocked)");
            }
            JsonObject content = cands.get(0).getAsJsonObject().getAsJsonObject("content");
            if (content == null || !content.has("parts")) {
                throw new RuntimeException("Gemini answer was empty");
            }
            StringBuilder sb = new StringBuilder();
            for (var el : content.getAsJsonArray("parts")) {
                JsonObject po = el.getAsJsonObject();
                if (po.has("text")) sb.append(po.get("text").getAsString());
            }
            return sb.toString();
        });
    }

    private static String shorten(String s) {
        if (s == null) return "";
        s = s.replace('\n', ' ');
        return s.length() > 220 ? s.substring(0, 220) + "..." : s;
    }
}
