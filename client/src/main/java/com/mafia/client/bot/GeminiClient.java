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
 * Gemini 무료 API 클라이언트 (Java 기본 HttpClient 사용, 외부 라이브러리 없음).
 * GEMINI_API_KEY가 없거나 HTTP 429·타임아웃·오류가 발생하면 재시도 없이 즉시 빈 값을 돌려 폴백시킨다.
 */
final class GeminiClient implements LlmTextGenerator {
    static final String DEFAULT_MODEL = "gemini-flash-lite-latest";
    static final int MAX_OUTPUT_TOKENS = 140;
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
    public Optional<String> generate(String prompt, long timeoutMillis) {
        if (!isConfigured() || prompt == null || prompt.isBlank()) {
            return Optional.empty();
        }
        try {
            if (!WINDOW.acquire(System.currentTimeMillis())) return Optional.empty();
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
        return "{\"contents\":[{\"parts\":[{\"text\":\"" + escapeJson(prompt) + "\"}]}],"
                + "\"generationConfig\":{\"maxOutputTokens\":" + MAX_OUTPUT_TOKENS + ",\"temperature\":0.7}}";
    }

    static String escapeJson(String s) {
        StringBuilder out = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        return out.toString();
    }

    /**
     * Gemini 응답 JSON에서 첫 번째 candidate의 parts[].text 값을 안전하게 추출한다.
     * 외부 JSON 라이브러리 없이 따옴표·줄바꿈·유니코드 이스케이프를 처리한다.
     */
    static Optional<String> extractFirstText(String json) {
        if (json == null || json.isEmpty()) return Optional.empty();
        int candidatesIdx = json.indexOf("\"candidates\"");
        int searchFrom = candidatesIdx >= 0 ? candidatesIdx : 0;
        int partsIdx = json.indexOf("\"parts\"", searchFrom);
        if (partsIdx >= 0) searchFrom = partsIdx;
        int textKeyIdx = json.indexOf("\"text\"", searchFrom);
        if (textKeyIdx < 0) return Optional.empty();
        int colonIdx = json.indexOf(':', textKeyIdx + 6);
        if (colonIdx < 0) return Optional.empty();
        int startQuote = json.indexOf('"', colonIdx + 1);
        if (startQuote < 0) return Optional.empty();

        StringBuilder sb = new StringBuilder();
        for (int i = startQuote + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                char next = json.charAt(++i);
                switch (next) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> {
                        if (i + 4 < json.length()) {
                            String hex = json.substring(i + 1, i + 5);
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                                i += 4;
                            } catch (NumberFormatException ignored) {
                                sb.append("\\u");
                            }
                        }
                    }
                    default -> sb.append(next);
                }
            } else if (c == '"') {
                String result = sb.toString().trim();
                return result.isEmpty() ? Optional.empty() : Optional.of(result);
            } else {
                sb.append(c);
            }
        }
        return Optional.empty();
    }
}
