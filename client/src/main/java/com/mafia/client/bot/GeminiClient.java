package com.mafia.client.bot;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Gemini 무료 API 클라이언트 (Java HttpClient, Gson).
 * GEMINI_API_KEY가 없거나 HTTP 429·타임아웃·오류가 발생하면 재시도 없이 즉시 빈 값을 돌려 폴백시킨다.
 */
final class GeminiClient implements LlmTextGenerator {
    static final String DEFAULT_MODEL = "gemini-flash-lite-latest";
    static final int MAX_OUTPUT_TOKENS = 420;
    private static final String ENDPOINT_TEMPLATE =
            "https://generativelanguage.googleapis.com/v1beta/models/%s:generateContent";

    static final RequestWindow WINDOW = new RequestWindow(Integer.getInteger("mafia.maxRpm", 12));
    private final String apiKey;
    private final String model;
    private final HttpClient http;

    static boolean hasApiKey() {
        return !readSetting("GEMINI_API_KEY").isBlank();
    }

    GeminiClient() {
        this(readSetting("GEMINI_API_KEY"), readSetting("GEMINI_MODEL"));
    }

    /** OS 환경 변수를 우선 읽고, 없으면 현재/상위 디렉터리의 .env 파일에서 읽는다. */
    private static String readSetting(String key) {
        if (Boolean.getBoolean("mafia.disableGemini")) return "";
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) return env;
        for (Path candidate : List.of(Path.of(".env"), Path.of("..", ".env"))) {
            String value = loadDotEnv(candidate).get(key);
            if (value != null && !value.isBlank()) return value;
        }
        return "";
    }

    static Map<String, String> loadDotEnv(Path path) {
        if (path == null || !Files.isRegularFile(path)) return Map.of();
        try {
            return parseDotEnv(Files.readAllLines(path, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return Map.of();
        }
    }

    static Map<String, String> parseDotEnv(List<String> lines) {
        Map<String, String> map = new HashMap<>();
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String k = line.substring(0, eq).trim();
            String v = line.substring(eq + 1).trim();
            if ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'"))) {
                v = v.length() >= 2 ? v.substring(1, v.length() - 1) : "";
            }
            if (!k.isEmpty()) map.put(k, v);
        }
        return map;
    }

    GeminiClient(String apiKey, String model) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = (model == null || model.isBlank()) ? DEFAULT_MODEL : model.trim();
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    @Override
    public boolean isConfigured() {
        return !apiKey.isEmpty();
    }

    @Override
    public Optional<String> generate(String prompt, long timeoutMillis) { return request(prompt, timeoutMillis, 0); }

    @Override
    public Optional<String> generateAction(String prompt, long timeoutMillis) {
        return request(prompt, timeoutMillis, RequestWindow.TALK_RESERVE);
    }

    private Optional<String> request(String prompt, long timeoutMillis, int reserve) {
        if (!isConfigured() || prompt == null || prompt.isBlank()) {
            return Optional.empty();
        }
        try {
            if (!WINDOW.acquire(System.currentTimeMillis(),prompt.length(),reserve)) {
                System.out.println(reserve > 0 ? "[Gemini] 행동은 로컬 판단 · 남은 호출은 발언에 사용"
                        : "[Gemini] 로컬 전환 · 호출량/입력량 한도 또는 429 대기");
                return Optional.empty();
            }
            String body = buildRequestJson(prompt);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(String.format(ENDPOINT_TEMPLATE, model)))
                    .timeout(Duration.ofMillis(Math.max(500L, timeoutMillis)))
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .header("x-goog-api-key", apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 429) {
                long retry = response.headers().firstValue("Retry-After")
                        .filter(s -> s.matches("[0-9]{1,8}")).map(Long::parseLong).orElse(60L);
                WINDOW.throttle(System.currentTimeMillis(),retry);
            }
            if (response.statusCode() != 200) {
                System.err.println("[GeminiClient] 호출 실패 (model=" + model + ", HTTP " + response.statusCode() + ")");
                return Optional.empty();
            }
            return extractFirstText(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            System.err.println("[GeminiClient] 호출 오류 (model=" + model + "): " + e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    static String buildRequestJson(String prompt) {
        return ModelTurn.request(prompt,MAX_OUTPUT_TOKENS);
    }

    static String escapeJson(String s) {
        String json=new com.google.gson.GsonBuilder().disableHtmlEscaping().create().toJson(s);
        return json.substring(1,json.length()-1);
    }

    static Optional<String> extractFirstText(String json) {
        try {
            var root=com.google.gson.JsonParser.parseString(json).getAsJsonObject();
            if (root.has("usageMetadata")) {
                var usage=root.getAsJsonObject("usageMetadata");
                if (usage.has("totalTokenCount")) WINDOW.tokens(usage.get("totalTokenCount").getAsLong());
            }
            var parts=root.getAsJsonArray("candidates").get(0).getAsJsonObject()
                    .getAsJsonObject("content").getAsJsonArray("parts");
            var text=new StringBuilder();
            for (var element:parts) {
                var part=element.getAsJsonObject();
                if (part.has("text") && !(part.has("thought") && part.get("thought").getAsBoolean()))
                    text.append(part.get("text").getAsString());
            }
            return Optional.of(text.toString().strip()).filter(t->!t.isBlank());
        } catch (RuntimeException e) { return Optional.empty(); }
    }
}
